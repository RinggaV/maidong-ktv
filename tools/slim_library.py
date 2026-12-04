#!/usr/bin/env python3
"""把官方 Muse 曲库「瘦身」成体积小一半以上的版本，供 App 直接下载。

为什么要瘦身：官方 muse.db 约 988MB，其中 **77% 是索引**（51 个），
而且大量是 App 用不到的 composite index（`disk_id` 系列 282MB、`name_trim` 系列 106MB）。
App 实际只用到十来个索引，重建后 374MB，行数/查询结果/执行计划完全一致。

产物（放到 Release `library` 标签）：
  muse-slim.db.gz   约 143MB（官方压缩包 420MB）
  library.json      {version, md5, size, dbSize, builtAt, source}

用法：
  python3 tools/slim_library.py --out dist
  python3 tools/slim_library.py --out dist --reuse-full /tmp/muse.db   # 跳过下载，本地验证
"""
import argparse
import base64
import gzip
import hashlib
import json
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
import urllib.request

LOGIN_URL = "https://mconn.cherryonline.cn/mls-api/v1/login"
SYNC_URL = "https://mconn.cherryonline.cn/mls-api/v1/sqlite/sync"
RSA_PUBLIC_KEY = (
    "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAucL0oFErd7REM6TSNa3EZdN1YaOs4J1eCybLPyoQ9ru3q1HU67agC9FzhrCG/RvAQUya5iPmQ8Caed05vqcCVcyJChmkSOGQ7DVShe2rGuTMNlpoRV6UzfcraaVS++7m2K/+kSZJ8OAhhhVuqPruMjsFYpdtstAwvyZT28b+eENwzpp9UHqsooZc7FZ0H8kTbs6XMkw4nIWo+4HoPAhNLEY+xdHvwY6drF/3WDTvsaoMrs73TVQCEEHzZNIz2H/is9VLMnIyOfnfcJi9br78Fj2xHzxu3sAySBOTVLmUMxqYh/g1ox5OXGcW93HJkQLkBi42tFAEkWYlYyl93+jbbQIDAQAB"
)
DEVICE_ID = "s00e04b021b2d"  # 与 App 内 MuseDbSync 保持一致
UA = "MaidongKTV/1.2"

# 表按依赖无关顺序复制（都是平表，没有外键约束）
TABLES = [
    "songs", "singers", "song_singer_relations", "playlists", "playlist_songs",
    "song_langs", "singer_areas", "singer_types", "tag_groups", "tag_relations",
    "albums", "movies",
]

# 只保留 App 真正会用到的索引（对应 MuseDatabase.kt 里的 SQL）。
# ⚠️ 增删这里之前，先确认 MuseDatabase 的查询是否还能命中索引：
#    改完用 `EXPLAIN QUERY PLAN <该查询>` 对比，不能出现新增的 SCAN。
KEEP_INDEXES = [
    # songs：首字母/全拼前缀 + 语言过滤 + 推荐排序 + 文件名查找
    "CREATE INDEX songs_name_cap ON songs(name_cap, rec_score DESC, local_hot_score DESC, hot_score DESC)",
    "CREATE INDEX songs_name_full ON songs(name_full, rec_score DESC, local_hot_score DESC, hot_score DESC)",
    "CREATE INDEX songs_lang ON songs(lang, rec_score DESC, local_hot_score DESC, hot_score DESC)",
    "CREATE INDEX songs_rec ON songs(rec_score DESC, local_hot_score DESC, hot_score DESC)",
    "CREATE INDEX songs_filename ON songs(filename)",
    # singers：首字母/全拼 + 地区/类型 + 热度排序
    "CREATE INDEX singers_name_cap ON singers(name_cap, hot_score DESC)",
    "CREATE INDEX singers_type_area ON singers(type, area, hot_score DESC)",
    "CREATE INDEX singers_area ON singers(area, hot_score DESC)",
    # 关联表 / 歌单
    #
    # ⚠️ `song_singer_relations(song_id)` **必须保留**：song 列表的投影里有一句
    #   (SELECT group_concat(sg.name,'、') FROM ssr JOIN singers ... WHERE ssr.song_id = s.id)
    # 没有这个索引就会对 78 万行做全表扫描（每行一次！）。2026-12-05 实测：
    # 缺索引时一次搜索 2.5s（PC）/ 卡死（盒子），补上后 0.13s。
    # 同理 playlist_songs 也要能按 song_id 反查。
    "CREATE INDEX ssr_singer ON song_singer_relations(singer_id)",
    "CREATE INDEX ssr_song ON song_singer_relations(song_id)",
    "CREATE INDEX ps_pl ON playlist_songs(playlist_id, sort_no)",
    "CREATE INDEX ps_song ON playlist_songs(song_id)",
]


def log(msg):
    print(f"[slim] {msg}", flush=True)


def encrypt_device_id() -> str:
    """RSA/PKCS1 加密 device_id（与 App 的 MuseDbSync.rsaEncrypt 等价，用 openssl 避免装依赖）。"""
    with tempfile.TemporaryDirectory() as tmp:
        pem = os.path.join(tmp, "pub.pem")
        plain = os.path.join(tmp, "plain.txt")
        enc = os.path.join(tmp, "enc.bin")
        with open(pem, "w") as f:
            f.write("-----BEGIN PUBLIC KEY-----\n")
            for i in range(0, len(RSA_PUBLIC_KEY), 64):
                f.write(RSA_PUBLIC_KEY[i:i + 64] + "\n")
            f.write("-----END PUBLIC KEY-----\n")
        with open(plain, "w") as f:
            f.write(json.dumps({"device_id": DEVICE_ID}))
        subprocess.run(
            ["openssl", "pkeyutl", "-encrypt", "-pubin", "-inkey", pem,
             "-pkeyopt", "rsa_padding_mode:pkcs1", "-in", plain, "-out", enc],
            check=True, capture_output=True,
        )
        with open(enc, "rb") as f:
            return base64.b64encode(f.read()).decode()


def login() -> str:
    body = json.dumps({
        "encrypted_data": encrypt_device_id(),
        "ip": "172.16.32.15", "dns": "", "router": "",
        "subnet_mask": "255.255.255.0", "channel": "common", "mode": "ott",
    }).encode()
    req = urllib.request.Request(LOGIN_URL, data=body, headers={
        "Content-Type": "application/json; charset=UTF-8", "Accept": "*/*", "User-Agent": UA})
    with urllib.request.urlopen(req, timeout=30) as r:
        cookie = (r.headers.get("Set-Cookie") or "").split(";")[0]
    if not cookie.startswith("muse-portal-connector="):
        raise RuntimeError("曲库登录失败：未拿到 muse-portal-connector cookie")
    return cookie


def sync(cookie: str) -> dict:
    body = json.dumps({"last_sync_at": 0, "music_file_type": 214}).encode()
    req = urllib.request.Request(SYNC_URL, data=body, headers={
        "Content-Type": "application/json; charset=UTF-8", "Accept": "*/*",
        "Cookie": cookie, "User-Agent": UA})
    with urllib.request.urlopen(req, timeout=30) as r:
        data = json.loads(r.read().decode())
    files = data.get("files") or []
    if not files:
        raise RuntimeError("曲库同步返回空 files（该设备可能未授权）")
    f = files[0]
    if not f.get("url"):
        raise RuntimeError("曲库同步未返回下载地址")
    return f


def download(url: str, dest: str) -> str:
    """下载官方压缩包，返回 md5。

    runner 到官方 CDN 的链路偶尔只有几十 KB/s 且会中途断流（2026-12-05 两次
    构建都挂在 120s 读超时上），所以必须：断点续传（Range）+ 多次重试 + 总预算。
    单纯一次 urlopen 在慢链路上必然失败。
    """
    budget_s = 45 * 60
    attempts = 8
    start_all = time.time()
    for attempt in range(1, attempts + 1):
        offset = os.path.getsize(dest) if os.path.exists(dest) else 0
        headers = {"User-Agent": UA}
        if offset > 0:
            headers["Range"] = f"bytes={offset}-"
            log(f"续传 from {offset // 1048576}MB（第 {attempt} 次尝试）")
        else:
            log(f"下载 {url.split('/')[2]}（第 {attempt} 次尝试）")
        digest = hashlib.md5()
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=90) as r, open(dest, "ab" if offset else "wb") as out:
                code = getattr(r, "status", 200)
                if offset and code == 200:
                    # 服务器忽略 Range：从头来
                    out.seek(0)
                    out.truncate()
                    offset = 0
                total = int(r.headers.get("Content-Length") or 0) + offset
                read = offset
                last = offset
                start = time.time()
                while True:
                    chunk = r.read(1 << 20)
                    if not chunk:
                        break
                    out.write(chunk)
                    digest.update(chunk)
                    read += len(chunk)
                    if total and read - last > 50 * 1024 * 1024:
                        last = read
                        log(f"  {read // 1048576}MB / {total // 1048576}MB  {(read - offset) / 1048576 / max(time.time() - start, .001):.1f}MB/s")
            if read >= 16 * 1024 * 1024:  # CDN 正常时 420MB；16MB 下限防半截就断
                log(f"下载完成 {os.path.getsize(dest) // 1048576}MB")
                break
            log(f"  链路中断在 {read // 1048576}MB，稍后续传")
        except Exception as e:  # noqa: BLE001 - 链路问题统一走重试
            log(f"  下载异常：{type(e).__name__}: {e}，稍后续传")
        if time.time() - start_all > budget_s:
            got = (os.path.getsize(dest) if os.path.exists(dest) else 0) // 1048576
            raise RuntimeError(f"下载超总预算 {budget_s // 60} 分钟，已得 {got}MB")
        time.sleep(min(30, 5 * attempt))
    else:
        raise RuntimeError("官方压缩包多次续传后仍不完整")
    # 续传过的文件不能只对最后一段做 md5：全量重算
    return md5_of(dest)


def decompress(gz_path: str, db_path: str) -> None:
    log("解压中 …")
    with gzip.open(gz_path, "rb") as src, open(db_path, "wb") as dst:
        shutil.copyfileobj(src, dst, 1 << 20)
    log(f"解压完成 {os.path.getsize(db_path) // 1048576}MB")


def slim(full_path: str, slim_path: str) -> None:
    """重建一个只带必要索引的库。表数据逐行照搬，不丢任何字段。"""
    if os.path.exists(slim_path):
        os.remove(slim_path)
    src = sqlite3.connect(full_path)
    cur = src.cursor()
    ddl = {n: s for (n, s) in cur.execute(
        "SELECT name,sql FROM sqlite_master WHERE type='table'").fetchall() if s}

    dst = sqlite3.connect(slim_path)
    dst.execute("PRAGMA page_size=4096")
    dst.execute("PRAGMA journal_mode=OFF")
    dst.execute("PRAGMA synchronous=OFF")
    dst.execute(f"ATTACH DATABASE '{full_path}' AS old")
    for table in TABLES:
        if table not in ddl:
            continue
        dst.execute(ddl[table].replace("CREATE TABLE", "CREATE TABLE IF NOT EXISTS", 1))
        cols = [r[1] for r in cur.execute(f"PRAGMA table_info({table})").fetchall()]
        col_sql = ",".join(f'"{c}"' for c in cols)
        dst.execute(f'INSERT INTO main."{table}"({col_sql}) SELECT {col_sql} FROM old."{table}"')
        rows = dst.execute(f'SELECT COUNT(*) FROM main."{table}"').fetchone()[0]
        log(f"  {table}: {rows} 行")
    dst.commit()
    for sql in KEEP_INDEXES:
        dst.execute(sql)
    dst.commit()
    dst.execute("DETACH DATABASE old")
    log("VACUUM …")
    dst.execute("VACUUM")
    dst.close()
    src.close()

    # 一致性自检：行数必须与原库一致
    a = sqlite3.connect(full_path)
    b = sqlite3.connect(slim_path)
    for table in TABLES:
        try:
            n1 = a.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
            n2 = b.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
        except sqlite3.Error:
            continue
        if n1 != n2:
            raise RuntimeError(f"表 {table} 行数不一致：{n1} != {n2}")
    a.close()

    # 关键索引自检：漏一个就可能让 App 退化成全表扫描（缺 ssr(song_id) 时搜索 2.5s→卡死）
    required = {
        "song_singer_relations": "song_id",
        "playlist_songs": "song_id",
    }
    for table, column in required.items():
        found = False
        for row in b.execute(f"PRAGMA index_list('{table}')"):
            cols = [info[2] for info in b.execute(f"PRAGMA index_info('{row[1]}')")]
            if cols and cols[0] == column:
                found = True
                break
        if not found:
            raise RuntimeError(f"精简库缺少 {table}({column}) 索引，App 查询会退化成全表扫描")
    b.close()
    log(f"瘦身完成 {os.path.getsize(slim_path) // 1048576}MB（原 {os.path.getsize(full_path) // 1048576}MB）")


def gzip_file(src: str, dst: str) -> None:
    log("gzip -9 压缩 …")
    with open(src, "rb") as f, gzip.open(dst, "wb", compresslevel=9) as g:
        shutil.copyfileobj(f, g, 1 << 20)
    log(f"压缩完成 {os.path.getsize(dst) // 1048576}MB")


def md5_of(path: str) -> str:
    h = hashlib.md5()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest().upper()


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="dist")
    ap.add_argument("--reuse-full", help="复用本地已解压的 muse.db，跳过登录/下载")
    ap.add_argument("--keep-tmp", action="store_true")
    args = ap.parse_args()

    os.makedirs(args.out, exist_ok=True)
    work = tempfile.mkdtemp(prefix="slimlib-")
    full = os.path.join(work, "muse.db")
    slim_db = os.path.join(work, "muse-slim.db")
    out_gz = os.path.join(args.out, "muse-slim.db.gz")
    out_json = os.path.join(args.out, "library.json")
    version = "0"
    source_md5 = ""

    try:
        if args.reuse_full:
            shutil.copyfile(args.reuse_full, full)
            log(f"复用本地库 {args.reuse_full}")
        else:
            cookie = login()
            meta = sync(cookie)
            version = str(meta.get("date") or meta.get("day") or meta.get("db_vc") or "0")
            log(f"官方版本 date={version} md5={meta.get('md5')}")
            gz = os.path.join(work, "muse.db.gz")
            source_md5 = download(meta["url"], gz)
            if meta.get("md5") and source_md5.lower() != meta["md5"].lower():
                raise RuntimeError(f"官方压缩包 MD5 不匹配：{source_md5} != {meta['md5']}")
            decompress(gz, full)
            os.remove(gz)

        slim(full, slim_db)
        gzip_file(slim_db, out_gz)

        size = os.path.getsize(out_gz)
        meta_out = {
            "version": version,
            "md5": md5_of(out_gz),
            "size": size,
            "dbSize": os.path.getsize(slim_db),
            "sourceMd5": source_md5,
            "builtAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "source": "muse-official/slim",
        }
        with open(out_json, "w") as f:
            json.dump(meta_out, f, ensure_ascii=False, indent=2)
        log(f"产物：{out_gz} {size // 1048576}MB  md5={meta_out['md5']}")
        log(f"元数据：{out_json}")
        return 0
    finally:
        if not args.keep_tmp:
            shutil.rmtree(work, ignore_errors=True)
        else:
            log(f"保留临时目录 {work}")


if __name__ == "__main__":
    sys.exit(main())
