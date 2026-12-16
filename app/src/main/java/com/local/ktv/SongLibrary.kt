package com.local.ktv

import org.json.JSONArray
import java.io.File
import java.util.Locale

class SongLibrary {
    @JvmField val rootDir = AppPaths.songsDir
    @JvmField val importDir = AppPaths.importDir
    private val indexFile = AppPaths.catalogFile
    private val localSongs = mutableListOf<Song>()
    private val remoteSongs = mutableListOf<Song>()
    @JvmField val muse = MuseDatabase()

    fun ensureDirs() {
        rootDir.mkdirs()
        importDir.mkdirs()
        indexFile.parentFile?.mkdirs()
    }

    fun catalogFile(): File = indexFile

    fun scanLocal(): List<Song> {
        ensureDirs()
        val found = mutableListOf<Song>()
        val visited = HashSet<String>()
        scanDir(rootDir, found, visited, 0)
        scanDir(importDir, found, visited, 0)
        File("/storage").listFiles().orEmpty()
            .filterNot { it.name == "emulated" || it.name == "self" }
            .forEach { root ->
                listOf(File(root, "KTV"), File(root, "songs"))
                    .filter(File::exists)
                    .forEach { scanDir(it, found, visited, 0) }
            }
        found.sortBy { it.title.orEmpty().lowercase(Locale.ROOT) }
        synchronized(localSongs) {
            localSongs.clear()
            localSongs.addAll(found)
            return localSongs.toList()
        }
    }

    fun loadCachedRemote(): List<Song> {
        val loaded = mutableListOf<Song>()
        runCatching {
            if (indexFile.exists()) {
                val array = JSONArray(indexFile.readText())
                repeat(array.length()) { loaded += Song.remote(array.getJSONObject(it)) }
            }
        }
        synchronized(remoteSongs) {
            remoteSongs.clear()
            remoteSongs.addAll(loaded)
            return remoteSongs.toList()
        }
    }

    fun saveRemote(array: JSONArray) {
        ensureDirs()
        indexFile.writeText(array.toString(2))
        loadCachedRemote()
    }

    fun clearRemoteCache(): Boolean {
        synchronized(remoteSongs) { remoteSongs.clear() }
        return indexFile.exists() && indexFile.delete()
    }

    fun allSongs(): List<Song> {
        val local = synchronized(localSongs) { localSongs.toList() }
        val remote = synchronized(remoteSongs) { remoteSongs.toList() }
        return local + remote
    }

    fun categories(): List<String> = linkedSetOf("全部").apply {
        allSongs().forEach { add(it.category?.takeIf(String::isNotEmpty) ?: "其他") }
    }.toList()

    fun languages(): List<String> = linkedSetOf("全部").apply {
        allSongs().forEach { add(it.language?.takeIf(String::isNotEmpty) ?: "其他") }
    }.toList()

    fun singers(): List<String> = linkedSetOf<String>().apply {
        allSongs().forEach { add(it.singer?.takeIf(String::isNotEmpty) ?: "未知歌手") }
    }.toList()

    fun targetFor(song: Song): File {
        val clean = "${song.singer}-${song.title}".replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val raw = song.downloadUrl.orEmpty()
        val dot = raw.lastIndexOf('.')
        val query = raw.indexOf('?', dot.coerceAtLeast(0))
        val candidate = if (dot >= 0) raw.substring(dot, if (query > dot) query else raw.length) else ".mp4"
        val extension = candidate.takeIf { it.length <= 8 && '/' !in it } ?: ".mp4"
        return File(rootDir, clean + extension)
    }

    private fun scanDir(dir: File, out: MutableList<Song>, visited: MutableSet<String>, depth: Int) {
        if (depth > MAX_SCAN_DEPTH) return
        val canonical = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
        if (!visited.add(canonical)) return
        dir.listFiles().orEmpty().forEach { file ->
            when {
                file.isDirectory -> scanDir(file, out, visited, depth + 1)
                isMedia(file.name) -> out += Song.local(file.absolutePath, file.name)
            }
        }
    }

    private fun isMedia(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        if (dot < 0 || dot >= name.length - 1) return false
        return name.substring(dot).lowercase(Locale.ROOT) in MEDIA_EXTENSIONS
    }

    private companion object {
        const val MAX_SCAN_DEPTH = 6
        val MEDIA_EXTENSIONS = setOf(".mp4", ".mkv", ".avi", ".ts", ".mp3", ".flac", ".wav")
    }
}
