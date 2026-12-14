package com.example.appagent.dependency

import com.example.appagent.logger.AppAgentLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class HttpFetcher {
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun getText(url: String): String? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "CodeBloomAppAgent/1.0")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                if (resp.code == 404) return null
                throw HttpStatusException(resp.code, "HTTP ${resp.code} for $url")
            }
            return resp.body?.string()
        }
    }

    fun headExists(url: String): Boolean {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "CodeBloomAppAgent/1.0")
            .head()
            .build()
        return try {
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    fun downloadToFile(url: String, targetFile: File): Long {
        targetFile.parentFile?.mkdirs()
        val tmp = File(targetFile.parentFile, "${targetFile.name}.tmp.${System.nanoTime()}")
        try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "CodeBloomAppAgent/1.0")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw HttpStatusException(resp.code, "HTTP ${resp.code} downloading $url")
                }
                val body = resp.body ?: throw IOException("Empty response body for $url")
                var total = 0L
                body.byteStream().use { input ->
                    FileOutputStream(tmp).use { output ->
                        val buf = ByteArray(16 * 1024)
                        var read: Int
                        while (input.read(buf).also { read = it } != -1) {
                            output.write(buf, 0, read)
                            total += read
                        }
                        output.flush()
                    }
                }
                if (targetFile.exists()) targetFile.delete()
                if (!tmp.renameTo(targetFile)) {
                    tmp.copyTo(targetFile, overwrite = true)
                    tmp.delete()
                }
                return total
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}

class HttpStatusException(val statusCode: Int, message: String) : IOException(message)

class HttpFetcherResilient(
    private val delegate: HttpFetcher = HttpFetcher(),
    private val maxAttempts: Int = 3
) {
    suspend fun getText(url: String): String? = withContext(Dispatchers.IO) {
        var lastError: Throwable? = null
        var backoffMs = 400L
        for (attempt in 1..maxAttempts) {
            try {
                return@withContext delegate.getText(url)
            } catch (e: HttpStatusException) {
                if (e.statusCode == 404 || e.statusCode == 400 || e.statusCode == 403) {
                    return@withContext null
                }
                lastError = e
            } catch (e: IOException) {
                lastError = e
            }
            if (attempt < maxAttempts) {
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(4000L)
            }
        }
        AppAgentLogger.w("HttpFetcher", "Failed text fetch after $maxAttempts attempts: $url (${lastError?.message})")
        null
    }

    suspend fun downloadToFile(url: String, targetFile: File): Long = withContext(Dispatchers.IO) {
        var lastError: Throwable? = null
        var backoffMs = 500L
        for (attempt in 1..maxAttempts) {
            try {
                return@withContext delegate.downloadToFile(url, targetFile)
            } catch (e: HttpStatusException) {
                if (e.statusCode == 404 || e.statusCode == 400 || e.statusCode == 403) {
                    throw e
                }
                lastError = e
            } catch (e: IOException) {
                lastError = e
            }
            if (attempt < maxAttempts) {
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(5000L)
            }
        }
        throw lastError ?: IOException("Failed to download $url")
    }
}

class CacheLayout(val rootDir: File) {
    val artifactsDir: File get() = File(rootDir, "artifacts").apply { mkdirs() }
    val pomsDir: File get() = File(rootDir, "poms").apply { mkdirs() }
    val modulesDir: File get() = File(rootDir, "modules").apply { mkdirs() }
    val metadataDir: File get() = File(rootDir, "metadata").apply { mkdirs() }
    val extractedAarsDir: File get() = File(rootDir, "extracted_aars").apply { mkdirs() }
    val graphsDir: File get() = File(rootDir, "graphs").apply { mkdirs() }
    val verificationFile: File get() = File(rootDir, "verification-metadata.json")

    fun artifactFile(groupId: String, artifactId: String, version: String, type: ArtifactType): File {
        val ext = when (type) {
            ArtifactType.AAR -> "aar"
            ArtifactType.JAR -> "jar"
            ArtifactType.POM -> "pom"
        }
        return File(artifactsDir, "${groupId.replace('.', '/')}/$artifactId/$version/$artifactId-$version.$ext")
    }

    fun pomFile(groupId: String, artifactId: String, version: String): File =
        File(pomsDir, "${groupId.replace('.', '/')}/$artifactId/$version/$artifactId-$version.pom")

    fun moduleFile(groupId: String, artifactId: String, version: String): File =
        File(modulesDir, "${groupId.replace('.', '/')}/$artifactId/$version/$artifactId-$version.module")

    fun mavenMetadataFile(groupId: String, artifactId: String): File =
        File(metadataDir, "${groupId.replace('.', '/')}/$artifactId/maven-metadata.xml")

    fun extractedAarDir(groupId: String, artifactId: String, version: String): File =
        File(extractedAarsDir, "${groupId.replace('.', '_')}_${artifactId}_$version")
}

class DependencyCache(val layout: CacheLayout) {
    fun getCachedArtifact(groupId: String, artifactId: String, version: String, type: ArtifactType): File? {
        val f = layout.artifactFile(groupId, artifactId, version, type)
        return if (f.exists() && f.isFile && f.length() > 0) f else null
    }

    fun getCachedPom(groupId: String, artifactId: String, version: String): String? {
        val f = layout.pomFile(groupId, artifactId, version)
        return if (f.exists() && f.length() > 0) runCatching { f.readText(Charsets.UTF_8) }.getOrNull() else null
    }

    fun putCachedPom(groupId: String, artifactId: String, version: String, content: String) {
        val f = layout.pomFile(groupId, artifactId, version)
        f.parentFile?.mkdirs()
        f.writeText(content, Charsets.UTF_8)
    }

    fun getCachedModule(groupId: String, artifactId: String, version: String): String? {
        val f = layout.moduleFile(groupId, artifactId, version)
        return if (f.exists() && f.length() > 0) runCatching { f.readText(Charsets.UTF_8) }.getOrNull() else null
    }

    fun putCachedModule(groupId: String, artifactId: String, version: String, content: String) {
        val f = layout.moduleFile(groupId, artifactId, version)
        f.parentFile?.mkdirs()
        f.writeText(content, Charsets.UTF_8)
    }

    fun clearAll() {
        layout.rootDir.deleteRecursively()
        layout.rootDir.mkdirs()
    }
}

class RepositoryManager(
    customRepos: List<Repository> = emptyList()
) {
    private val repos = mutableListOf<Repository>()

    init {
        repos.addAll(DEFAULT_REPOSITORIES)
        customRepos.forEach { custom ->
            if (repos.none { it.baseUrl == custom.baseUrl }) repos.add(custom)
        }
        repos.sortBy { it.priority }
    }

    fun getRepositories(): List<Repository> = repos.toList()

    fun addRepository(repo: Repository) {
        if (repos.none { it.baseUrl == repo.baseUrl }) {
            repos.add(repo)
            repos.sortBy { it.priority }
        }
    }

    companion object {
        val DEFAULT_REPOSITORIES = listOf(
            Repository("google", "Google Maven", "https://dl.google.com/dl/android/maven2", RepositoryType.GOOGLE_MAVEN, 10),
            Repository("central", "Maven Central", "https://repo1.maven.org/maven2", RepositoryType.MAVEN_CENTRAL, 20),
            Repository("jitpack", "JitPack", "https://jitpack.io", RepositoryType.JITPACK, 50)
        )
    }
}

class ModuleCacheManager(
    val layout: CacheLayout,
    val cache: DependencyCache,
    val fetcher: HttpFetcherResilient,
    val repositoryManager: RepositoryManager
) {
    suspend fun fetchPom(groupId: String, artifactId: String, version: String): Pair<String, String>? {
        val cached = cache.getCachedPom(groupId, artifactId, version)
        if (cached != null) {
            return cached to findRepoHint(groupId)
        }
        for (repo in repositoryManager.getRepositories()) {
            val url = repo.pomUrl(groupId, artifactId, version)
            val content = fetcher.getText(url)
            if (content != null && content.contains("<project")) {
                cache.putCachedPom(groupId, artifactId, version, content)
                return content to repo.baseUrl
            }
        }
        return null
    }

    suspend fun fetchGradleModule(groupId: String, artifactId: String, version: String): Pair<String, String>? {
        val cached = cache.getCachedModule(groupId, artifactId, version)
        if (cached != null) {
            return cached to findRepoHint(groupId)
        }
        for (repo in repositoryManager.getRepositories()) {
            val url = repo.moduleUrl(groupId, artifactId, version)
            val content = fetcher.getText(url)
            if (content != null && content.trimStart().startsWith("{")) {
                cache.putCachedModule(groupId, artifactId, version, content)
                return content to repo.baseUrl
            }
        }
        return null
    }

    suspend fun fetchMavenMetadata(groupId: String, artifactId: String): String? {
        val f = layout.mavenMetadataFile(groupId, artifactId)
        if (f.exists() && System.currentTimeMillis() - f.lastModified() < 6 * 3600_000L) {
            return runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
        }
        for (repo in repositoryManager.getRepositories()) {
            val url = repo.metadataUrl(groupId, artifactId)
            val content = fetcher.getText(url)
            if (content != null && content.contains("<metadata")) {
                f.parentFile?.mkdirs()
                f.writeText(content, Charsets.UTF_8)
                return content
            }
        }
        return null
    }

    private fun findRepoHint(groupId: String): String = when {
        groupId.startsWith("androidx.") || groupId.startsWith("com.google.android") ->
            "https://dl.google.com/dl/android/maven2"
        groupId.startsWith("com.github.") ->
            "https://jitpack.io"
        else ->
            "https://repo1.maven.org/maven2"
    }
}

class VerificationMetadata(
    private val file: File,
    private val strictVerification: Boolean = false
) {
    private val lock = Any()
    private val verifiedHashes = mutableMapOf<String, String>()

    init {
        load()
    }

    private fun load() {
        if (!file.exists()) return
        runCatching {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val map = obj.optJSONObject("artifacts") ?: return
            map.keys().forEach { key ->
                verifiedHashes[key] = map.optString(key)
            }
        }
    }

    fun verifyOrRecord(coordinate: String, artifactFile: File): Boolean {
        val actual = sha256(artifactFile)
        synchronized(lock) {
            val expected = verifiedHashes[coordinate]
            if (expected != null && expected.isNotEmpty()) {
                val match = expected.equals(actual, ignoreCase = true)
                if (!match && !strictVerification) {
                    AppAgentLogger.w("VerificationMetadata", "Checksum changed for $coordinate (lenient mode: updating)")
                    verifiedHashes[coordinate] = actual
                    saveLocked()
                    return true
                }
                return match
            }
            verifiedHashes[coordinate] = actual
            saveLocked()
            return true
        }
    }

    private fun saveLocked() {
        runCatching {
            file.parentFile?.mkdirs()
            val root = JSONObject()
            val artifactsObj = JSONObject()
            verifiedHashes.forEach { (k, v) -> artifactsObj.put(k, v) }
            root.put("artifacts", artifactsObj)
            file.writeText(root.toString(2), Charsets.UTF_8)
        }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            var read: Int
            while (input.read(buf).also { read = it } != -1) {
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

data class GraphCacheKey(
    val requests: List<String>,
    val minSdk: Int,
    val repos: List<String>
) {
    fun toHash(): String {
        val raw = "${requests.sorted().joinToString("|")}::$minSdk::${repos.joinToString(",")}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

data class SerializableGraph(
    val artifacts: List<ResolvedArtifact>,
    val conflicts: List<VersionConflict>,
    val warnings: List<String>,
    val cachedAtMs: Long
)

class GraphCacheStore(private val graphsDir: File) {
    init {
        if (!graphsDir.exists()) graphsDir.mkdirs()
    }

    fun get(key: GraphCacheKey, ttlMs: Long = 24 * 3600_000L): SerializableGraph? {
        val file = File(graphsDir, "${key.toHash()}.json")
        if (!file.exists()) return null
        if (System.currentTimeMillis() - file.lastModified() > ttlMs) return null
        return runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val artifacts = mutableListOf<ResolvedArtifact>()
            val arr = root.optJSONArray("artifacts") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                artifacts.add(
                    ResolvedArtifact(
                        groupId = o.getString("groupId"),
                        artifactId = o.getString("artifactId"),
                        version = o.getString("version"),
                        type = ArtifactType.valueOf(o.getString("type")),
                        scope = Scope.valueOf(o.getString("scope")),
                        repositoryUrl = o.optString("repositoryUrl"),
                        isProvidedOnly = o.optBoolean("isProvidedOnly", false)
                    )
                )
            }
            val conflicts = mutableListOf<VersionConflict>()
            val cArr = root.optJSONArray("conflicts") ?: JSONArray()
            for (i in 0 until cArr.length()) {
                val o = cArr.getJSONObject(i)
                val reqs = mutableListOf<String>()
                val rArr = o.optJSONArray("requestedVersions") ?: JSONArray()
                for (j in 0 until rArr.length()) reqs.add(rArr.getString(j))
                conflicts.add(
                    VersionConflict(
                        groupId = o.getString("groupId"),
                        artifactId = o.getString("artifactId"),
                        requestedVersions = reqs,
                        selectedVersion = o.getString("selectedVersion"),
                        strategy = o.getString("strategy")
                    )
                )
            }
            val warnings = mutableListOf<String>()
            val wArr = root.optJSONArray("warnings") ?: JSONArray()
            for (i in 0 until wArr.length()) warnings.add(wArr.getString(i))
            SerializableGraph(artifacts, conflicts, warnings, root.optLong("cachedAtMs", 0L))
        }.getOrNull()
    }

    fun put(key: GraphCacheKey, graph: ResolutionGraph) {
        runCatching {
            val file = File(graphsDir, "${key.toHash()}.json")
            val root = JSONObject()
            root.put("cachedAtMs", System.currentTimeMillis())
            val arr = JSONArray()
            graph.resolvedArtifacts.forEach { a ->
                arr.put(
                    JSONObject()
                        .put("groupId", a.groupId)
                        .put("artifactId", a.artifactId)
                        .put("version", a.version)
                        .put("type", a.type.name)
                        .put("scope", a.scope.name)
                        .put("repositoryUrl", a.repositoryUrl)
                        .put("isProvidedOnly", a.isProvidedOnly)
                )
            }
            root.put("artifacts", arr)
            val cArr = JSONArray()
            graph.conflicts.forEach { c ->
                cArr.put(
                    JSONObject()
                        .put("groupId", c.groupId)
                        .put("artifactId", c.artifactId)
                        .put("requestedVersions", JSONArray(c.requestedVersions))
                        .put("selectedVersion", c.selectedVersion)
                        .put("strategy", c.strategy)
                )
            }
            root.put("conflicts", cArr)
            root.put("warnings", JSONArray(graph.warnings))
            file.writeText(root.toString(), Charsets.UTF_8)
        }
    }
}
