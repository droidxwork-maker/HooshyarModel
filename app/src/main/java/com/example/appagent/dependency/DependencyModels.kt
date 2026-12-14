package com.example.appagent.dependency

enum class ArtifactType {
    AAR, JAR, POM;

    companion object {
        fun fromPackaging(packaging: String?): ArtifactType = when (packaging?.trim()?.lowercase()) {
            "aar" -> AAR
            "pom" -> POM
            else -> JAR
        }
    }
}

enum class Scope {
    COMPILE, RUNTIME, PROVIDED, TEST;

    companion object {
        fun fromString(raw: String?): Scope = when (raw?.trim()?.lowercase()) {
            "runtime" -> RUNTIME
            "provided", "compileonly" -> PROVIDED
            "test", "testimplementation" -> TEST
            else -> COMPILE
        }
    }
}

enum class RepositoryType {
    GOOGLE_MAVEN, MAVEN_CENTRAL, JITPACK, CUSTOM
}

data class Repository(
    val id: String,
    val name: String,
    val baseUrl: String,
    val type: RepositoryType = RepositoryType.CUSTOM,
    val priority: Int = 100
) {
    fun artifactBaseUrl(groupId: String, artifactId: String, version: String): String {
        val groupPath = groupId.replace('.', '/')
        val trimmedBase = baseUrl.trimEnd('/')
        return "$trimmedBase/$groupPath/$artifactId/$version"
    }

    fun pomUrl(groupId: String, artifactId: String, version: String): String =
        "${artifactBaseUrl(groupId, artifactId, version)}/$artifactId-$version.pom"

    fun moduleUrl(groupId: String, artifactId: String, version: String): String =
        "${artifactBaseUrl(groupId, artifactId, version)}/$artifactId-$version.module"

    fun metadataUrl(groupId: String, artifactId: String): String {
        val groupPath = groupId.replace('.', '/')
        val trimmedBase = baseUrl.trimEnd('/')
        return "$trimmedBase/$groupPath/$artifactId/maven-metadata.xml"
    }

    fun binaryUrl(groupId: String, artifactId: String, version: String, type: ArtifactType): String {
        val ext = when (type) {
            ArtifactType.AAR -> "aar"
            ArtifactType.JAR -> "jar"
            ArtifactType.POM -> "pom"
        }
        return "${artifactBaseUrl(groupId, artifactId, version)}/$artifactId-$version.$ext"
    }
}

data class Exclusion(
    val groupId: String,
    val artifactId: String
) {
    fun matches(g: String, a: String): Boolean =
        (groupId == "*" || groupId == g) && (artifactId == "*" || artifactId == a)
}

data class DependencyRequest(
    val groupId: String,
    val artifactId: String,
    val versionConstraint: String,
    val scope: Scope = Scope.COMPILE,
    val exclusions: List<Exclusion> = emptyList(),
    val isTransitive: Boolean = true,
    val requestedBy: String = "root"
) {
    val groupArtifactKey: String get() = "$groupId:$artifactId"
    val coordinate: String get() = "$groupId:$artifactId:$versionConstraint"
}

data class VersionConflict(
    val groupId: String,
    val artifactId: String,
    val requestedVersions: List<String>,
    val selectedVersion: String,
    val strategy: String
)

data class ResolvedArtifact(
    val groupId: String,
    val artifactId: String,
    val version: String,
    val type: ArtifactType,
    val scope: Scope,
    val repositoryUrl: String,
    val localPath: String? = null,
    val sha256: String? = null,
    val transitiveDeps: List<DependencyRequest> = emptyList(),
    val isProvidedOnly: Boolean = false
) {
    val coordinate: String get() = "$groupId:$artifactId:$version"
    val groupArtifactKey: String get() = "$groupId:$artifactId"
}

data class ResolutionGraph(
    val rootRequests: List<DependencyRequest>,
    val resolvedArtifacts: List<ResolvedArtifact>,
    val conflicts: List<VersionConflict>,
    val warnings: List<String> = emptyList()
)

data class ResolutionResult(
    val success: Boolean,
    val graph: ResolutionGraph,
    val downloadedCount: Int = 0,
    val cachedCount: Int = 0,
    val failedCoordinates: List<String> = emptyList(),
    val errorMessage: String? = null
)

class MavenVersion(val raw: String) : Comparable<MavenVersion> {
    private val normalized = raw.trim()
    private val parts: List<Part>

    init {
        parts = parseParts(normalized)
    }

    sealed class Part : Comparable<Part> {
        data class Numeric(val value: Long) : Part() {
            override fun compareTo(other: Part): Int = when (other) {
                is Numeric -> value.compareTo(other.value)
                is Qualifier -> 1
            }
        }

        data class Qualifier(val label: String) : Part() {
            private val rank: Int = qualifierRank(label.lowercase())

            override fun compareTo(other: Part): Int = when (other) {
                is Numeric -> -1
                is Qualifier -> {
                    val r = rank.compareTo(other.rank)
                    if (r != 0) r else label.lowercase().compareTo(other.label.lowercase())
                }
            }

            companion object {
                private fun qualifierRank(q: String): Int = when {
                    q.startsWith("dev") -> 1
                    q.startsWith("alpha") || q == "a" -> 2
                    q.startsWith("beta") || q == "b" -> 3
                    q.startsWith("milestone") || q == "m" -> 4
                    q.startsWith("rc") || q.startsWith("cr") -> 5
                    q.contains("snapshot") -> 6
                    q.isEmpty() || q == "ga" || q == "final" || q == "release" -> 7
                    else -> 8
                }
            }
        }
    }

    override fun compareTo(other: MavenVersion): Int {
        val max = maxOf(parts.size, other.parts.size)
        for (i in 0 until max) {
            val a = parts.getOrNull(i)
            val b = other.parts.getOrNull(i)
            if (a == null && b == null) return 0
            if (a == null) {
                return if (b is Part.Qualifier) 1 else -1
            }
            if (b == null) {
                return if (a is Part.Qualifier) -1 else 1
            }
            val cmp = a.compareTo(b)
            if (cmp != 0) return cmp
        }
        return 0
    }

    override fun equals(other: Any?): Boolean =
        other is MavenVersion && compareTo(other) == 0 && normalized == other.normalized

    override fun hashCode(): Int = normalized.hashCode()

    override fun toString(): String = normalized

    companion object {
        private fun parseParts(v: String): List<Part> {
            if (v.isEmpty()) return emptyList()
            val result = mutableListOf<Part>()
            val token = StringBuilder()
            var inDigits: Boolean? = null

            fun flush() {
                if (token.isEmpty()) return
                val str = token.toString()
                token.clear()
                val num = str.toLongOrNull()
                if (num != null) result.add(Part.Numeric(num))
                else result.add(Part.Qualifier(str))
            }

            for (ch in v) {
                when {
                    ch == '.' || ch == '-' || ch == '_' || ch == '+' -> {
                        flush()
                        inDigits = null
                    }
                    ch.isDigit() -> {
                        if (inDigits == false) flush()
                        inDigits = true
                        token.append(ch)
                    }
                    else -> {
                        if (inDigits == true) flush()
                        inDigits = false
                        token.append(ch)
                    }
                }
            }
            flush()
            return result
        }
    }
}

object VersionRangeResolver {
    fun isRange(constraint: String): Boolean {
        val c = constraint.trim()
        return c.startsWith("[") || c.startsWith("(") || c.endsWith("+")
    }

    fun matches(version: String, constraint: String): Boolean {
        val c = constraint.trim()
        if (c.isEmpty() || c == "+" || c == "latest.release" || c == "latest.integration") return true
        if (c.endsWith("+")) {
            val prefix = c.dropLast(1).trimEnd('.')
            return version == prefix || version.startsWith("$prefix.")
        }
        if ((c.startsWith("[") || c.startsWith("(")) && (c.endsWith("]") || c.endsWith(")"))) {
            val inclusiveMin = c.startsWith("[")
            val inclusiveMax = c.endsWith("]")
            val inner = c.substring(1, c.length - 1)
            val bounds = inner.split(",").map { it.trim() }
            if (bounds.size == 1) {
                return MavenVersion(version).compareTo(MavenVersion(bounds[0])) == 0
            }
            val minBound = bounds[0]
            val maxBound = bounds[1]
            val mv = MavenVersion(version)
            if (minBound.isNotEmpty()) {
                val cmpMin = mv.compareTo(MavenVersion(minBound))
                if (if (inclusiveMin) cmpMin < 0 else cmpMin <= 0) return false
            }
            if (maxBound.isNotEmpty()) {
                val cmpMax = mv.compareTo(MavenVersion(maxBound))
                if (if (inclusiveMax) cmpMax > 0 else cmpMax >= 0) return false
            }
            return true
        }
        return MavenVersion(version).compareTo(MavenVersion(c)) == 0
    }

    fun selectBest(candidates: List<String>, constraint: String): String? {
        val matching = candidates.filter { matches(it, constraint) }
        return matching.maxWithOrNull { a, b -> MavenVersion(a).compareTo(MavenVersion(b)) }
            ?: candidates.maxWithOrNull { a, b -> MavenVersion(a).compareTo(MavenVersion(b)) }
    }
}

data class RichVersionConstraint(
    val strictly: String? = null,
    val require: String? = null,
    val prefer: String? = null,
    val rejects: List<String> = emptyList()
) {
    fun effectiveConstraint(): String = strictly ?: require ?: prefer ?: "+"

    fun isRejected(version: String): Boolean =
        rejects.any { VersionRangeResolver.matches(version, it) }
}
