package com.example.appagent.dependency

import com.example.appagent.logger.AppAgentLogger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.StringReader
import java.util.concurrent.ConcurrentHashMap

data class GradleModuleDependency(
    val group: String,
    val module: String,
    val constraint: RichVersionConstraint,
    val excludes: List<Exclusion> = emptyList()
)

data class GradleModuleFile(
    val name: String,
    val url: String,
    val size: Long = 0L,
    val sha256: String? = null
)

data class GradleModuleVariant(
    val name: String,
    val attributes: Map<String, String>,
    val dependencies: List<GradleModuleDependency>,
    val files: List<GradleModuleFile>
)

data class ParsedGradleModule(
    val group: String,
    val module: String,
    val version: String,
    val variants: List<GradleModuleVariant>
) {
    fun bestVariantForSdk(targetMinSdk: Int, preferRuntime: Boolean = true): GradleModuleVariant? {
        val candidates = variants.filter { v ->
            val cat = v.attributes["org.gradle.category"] ?: "library"
            if (cat in setOf("documentation", "enforced-platform", "platform")) return@filter false
            val usage = v.attributes["org.gradle.usage"] ?: ""
            if (usage.contains("sources", ignoreCase = true) || usage.contains("javadoc", ignoreCase = true)) {
                return@filter false
            }
            if (v.name.contains("sources", ignoreCase = true) || v.name.contains("javadoc", ignoreCase = true)) {
                return@filter false
            }
            val minSdkAttr = v.attributes["com.android.build.api.attributes.MinSdkAttr"]?.toIntOrNull()
            if (minSdkAttr != null && minSdkAttr > targetMinSdk) return@filter false
            v.files.isNotEmpty() || v.dependencies.isNotEmpty()
        }
        if (candidates.isEmpty()) return null
        return candidates.maxByOrNull { v ->
            var score = 0
            val usage = v.attributes["org.gradle.usage"] ?: ""
            val env = v.attributes["org.gradle.jvm.environment"] ?: ""
            val libElem = v.attributes["org.gradle.libraryelements"] ?: ""
            val kotlinPlatform = v.attributes["org.jetbrains.kotlin.platform.type"] ?: ""

            if (preferRuntime && usage.contains("runtime")) score += 40
            if (!preferRuntime && usage.contains("api")) score += 40
            if (env == "android") score += 30 else if (env == "standard-jvm") score += 10
            if (kotlinPlatform == "androidJvm" || kotlinPlatform == "jvm") score += 20
            if (libElem == "aar") score += 25 else if (libElem == "jar") score += 15
            if (v.name.contains("release", ignoreCase = true)) score += 10
            if (v.name.contains("android", ignoreCase = true)) score += 10
            if (v.files.any { it.name.endsWith(".aar") || it.name.endsWith(".jar") }) score += 15
            score
        }
    }
}

object GradleModuleParser {
    fun parse(jsonText: String): ParsedGradleModule? = runCatching {
        val root = JSONObject(jsonText)
        val comp = root.optJSONObject("component") ?: return@runCatching null
        val group = comp.optString("group")
        val module = comp.optString("module")
        val version = comp.optString("version")
        val variantsArr = root.optJSONArray("variants") ?: JSONArray()
        val variants = mutableListOf<GradleModuleVariant>()

        for (i in 0 until variantsArr.length()) {
            val vo = variantsArr.getJSONObject(i)
            val vName = vo.optString("name")
            val attrsObj = vo.optJSONObject("attributes") ?: JSONObject()
            val attrs = mutableMapOf<String, String>()
            attrsObj.keys().forEach { k -> attrs[k] = attrsObj.opt(k)?.toString() ?: "" }

            val depsArr = vo.optJSONArray("dependencies") ?: JSONArray()
            val deps = mutableListOf<GradleModuleDependency>()
            for (j in 0 until depsArr.length()) {
                val d = depsArr.getJSONObject(j)
                val dg = d.optString("group")
                val dm = d.optString("module")
                if (dg.isBlank() || dm.isBlank()) continue
                val verObj = d.optJSONObject("version")
                val rejects = mutableListOf<String>()
                verObj?.optJSONArray("rejects")?.let { rArr ->
                    for (k in 0 until rArr.length()) rejects.add(rArr.getString(k))
                }
                val constraint = RichVersionConstraint(
                    strictly = verObj?.optString("strictly")?.takeIf { it.isNotEmpty() },
                    require = verObj?.optString("requires")?.takeIf { it.isNotEmpty() },
                    prefer = verObj?.optString("prefers")?.takeIf { it.isNotEmpty() },
                    rejects = rejects
                )
                val exArr = d.optJSONArray("excludes") ?: JSONArray()
                val excludes = mutableListOf<Exclusion>()
                for (k in 0 until exArr.length()) {
                    val eo = exArr.getJSONObject(k)
                    excludes.add(Exclusion(eo.optString("group", "*"), eo.optString("module", "*")))
                }
                deps.add(GradleModuleDependency(dg, dm, constraint, excludes))
            }

            val filesArr = vo.optJSONArray("files") ?: JSONArray()
            val files = mutableListOf<GradleModuleFile>()
            for (j in 0 until filesArr.length()) {
                val fo = filesArr.getJSONObject(j)
                files.add(
                    GradleModuleFile(
                        name = fo.optString("name"),
                        url = fo.optString("url"),
                        size = fo.optLong("size", 0L),
                        sha256 = fo.optString("sha256").takeIf { it.isNotEmpty() }
                    )
                )
            }
            variants.add(GradleModuleVariant(vName, attrs, deps, files))
        }

        ParsedGradleModule(group, module, version, variants)
    }.getOrNull()
}

data class MavenMetadata(
    val latest: String?,
    val release: String?,
    val versions: List<String>
)

object MavenMetadataParser {
    fun parse(xml: String): MavenMetadata {
        var latest: String? = null
        var release: String? = null
        val versions = mutableListOf<String>()
        runCatching {
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            parser.setInput(StringReader(xml))
            var tag = ""
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> tag = parser.name
                    XmlPullParser.TEXT -> {
                        val txt = parser.text?.trim().orEmpty()
                        if (txt.isNotEmpty()) {
                            when (tag) {
                                "latest" -> latest = txt
                                "release" -> release = txt
                                "version" -> versions.add(txt)
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> tag = ""
                }
                event = parser.next()
            }
        }
        return MavenMetadata(latest, release, versions)
    }
}

data class ParsedPom(
    val groupId: String,
    val artifactId: String,
    val version: String,
    val packaging: String,
    val parent: Triple<String, String, String>? = null,
    val properties: Map<String, String> = emptyMap(),
    val dependencyManagement: List<DependencyRequest> = emptyList(),
    val dependencies: List<DependencyRequest> = emptyList(),
    val relocatedTo: Triple<String, String, String>? = null
)

class PomParser(
    private val moduleCache: ModuleCacheManager
) {
    suspend fun parseWithParentChain(
        groupId: String,
        artifactId: String,
        version: String,
        targetMinSdk: Int = 24
    ): Pair<ParsedPom, String>? {
        val chain = mutableListOf<ParsedPom>()
        var curG = groupId
        var curA = artifactId
        var curV = version
        var primaryRepoUrl = ""
        val visited = mutableSetOf<String>()

        for (depth in 0 until 8) {
            val key = "$curG:$curA:$curV"
            if (!visited.add(key)) break
            val fetched = moduleCache.fetchPom(curG, curA, curV) ?: break
            if (depth == 0) primaryRepoUrl = fetched.second
            val parsed = parseRawXml(fetched.first, curG, curA, curV)
            chain.add(parsed)
            val parent = parsed.parent ?: break
            curG = parent.first
            curA = parent.second
            curV = parent.third
        }

        if (chain.isEmpty()) return null

        // Merge properties from root parent down to leaf
        val mergedProps = mutableMapOf<String, String>()
        val leaf = chain[0]
        mergedProps["project.groupId"] = leaf.groupId
        mergedProps["project.artifactId"] = leaf.artifactId
        mergedProps["project.version"] = leaf.version
        mergedProps["pom.groupId"] = leaf.groupId
        mergedProps["pom.artifactId"] = leaf.artifactId
        mergedProps["pom.version"] = leaf.version

        for (i in chain.indices.reversed()) {
            chain[i].properties.forEach { (k, v) -> mergedProps[k] = v }
        }

        fun resolveProp(raw: String): String {
            var cur = raw.trim()
            repeat(5) {
                val replaced = PROPERTY_REGEX.replace(cur) { match ->
                    val name = match.groupValues[1]
                    mergedProps[name] ?: match.value
                }
                if (replaced == cur) return cur
                cur = replaced
            }
            return cur
        }

        // Merge dependencyManagement from parent down to child, plus BOM imports
        val managedMap = LinkedHashMap<String, DependencyRequest>()
        for (i in chain.indices.reversed()) {
            for (dm in chain[i].dependencyManagement) {
                val g = resolveProp(dm.groupId)
                val a = resolveProp(dm.artifactId)
                val v = resolveProp(dm.versionConstraint)
                if (dm.scope == Scope.PROVIDED && dm.requestedBy == "bom-import") {
                    importBom(g, a, v, managedMap, mutableSetOf())
                } else {
                    managedMap["$g:$a"] = dm.copy(groupId = g, artifactId = a, versionConstraint = v)
                }
            }
        }

        // Merge dependencies: only preserve leaf's packaging!
        val leafPackaging = leaf.packaging.ifBlank { "jar" }
        val resolvedDeps = mutableListOf<DependencyRequest>()
        val seenDeps = mutableSetOf<String>()

        for (i in chain.indices) {
            for (d in chain[i].dependencies) {
                val g = resolveProp(d.groupId)
                val a = resolveProp(d.artifactId)
                val key = "$g:$a"
                if (!seenDeps.add(key)) continue
                val managed = managedMap[key]
                var v = resolveProp(d.versionConstraint)
                if (v.isBlank() && managed != null) v = managed.versionConstraint
                if (v.isBlank()) continue
                val scope = if (d.scope == Scope.COMPILE && managed != null && managed.scope == Scope.PROVIDED) {
                    Scope.PROVIDED
                } else d.scope
                if (scope == Scope.TEST) continue
                val exclusions = (d.exclusions + (managed?.exclusions ?: emptyList())).distinct()
                resolvedDeps.add(
                    DependencyRequest(
                        groupId = g,
                        artifactId = a,
                        versionConstraint = v,
                        scope = scope,
                        exclusions = exclusions,
                        isTransitive = true,
                        requestedBy = "${leaf.groupId}:${leaf.artifactId}:${leaf.version}"
                    )
                )
            }
        }

        val finalPom = leaf.copy(
            packaging = leafPackaging,
            properties = mergedProps,
            dependencyManagement = managedMap.values.toList(),
            dependencies = resolvedDeps
        )
        return finalPom to primaryRepoUrl
    }

    private suspend fun importBom(
        g: String,
        a: String,
        v: String,
        managedMap: MutableMap<String, DependencyRequest>,
        visited: MutableSet<String>
    ) {
        val key = "$g:$a:$v"
        if (!visited.add(key)) return
        val fetched = moduleCache.fetchPom(g, a, v) ?: return
        val bom = parseRawXml(fetched.first, g, a, v)
        val props = bom.properties.toMutableMap()
        props["project.groupId"] = bom.groupId
        props["project.version"] = bom.version
        bom.dependencyManagement.forEach { entry ->
            val eg = substitute(entry.groupId, props)
            val ea = substitute(entry.artifactId, props)
            val ev = substitute(entry.versionConstraint, props)
            if (entry.requestedBy == "bom-import") {
                importBom(eg, ea, ev, managedMap, visited)
            } else {
                managedMap.putIfAbsent("$eg:$ea", entry.copy(groupId = eg, artifactId = ea, versionConstraint = ev))
            }
        }
    }

    private fun substitute(raw: String, props: Map<String, String>): String {
        var cur = raw.trim()
        repeat(4) {
            val next = PROPERTY_REGEX.replace(cur) { m -> props[m.groupValues[1]] ?: m.value }
            if (next == cur) return cur
            cur = next
        }
        return cur
    }

    fun parseRawXml(xml: String, defaultGroup: String, defaultArtifact: String, defaultVersion: String): ParsedPom {
        var groupId = ""
        var artifactId = ""
        var version = ""
        var packaging = ""
        var parentG = ""
        var parentA = ""
        var parentV = ""
        val props = mutableMapOf<String, String>()
        val depMgmt = mutableListOf<DependencyRequest>()
        val deps = mutableListOf<DependencyRequest>()
        var relocated: Triple<String, String, String>? = null

        runCatching {
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            parser.setInput(StringReader(xml))
            val path = mutableListOf<String>()

            var curDepG = ""
            var curDepA = ""
            var curDepV = ""
            var curDepScope = ""
            var curDepOpt = false
            var curDepType = ""
            var curExclG = ""
            var curExclA = ""
            val curExclusions = mutableListOf<Exclusion>()
            var relocG = ""
            var relocA = ""
            var relocV = ""

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val name = parser.name
                        path.add(name)
                        val joined = path.joinToString("/")
                        if (joined.endsWith("/dependencies/dependency")) {
                            curDepG = ""; curDepA = ""; curDepV = ""; curDepScope = ""; curDepOpt = false; curDepType = ""
                            curExclusions.clear()
                        } else if (joined.endsWith("/exclusions/exclusion")) {
                            curExclG = ""; curExclA = ""
                        } else if (joined == "project/distributionManagement/relocation") {
                            relocG = ""; relocA = ""; relocV = ""
                        }
                    }
                    XmlPullParser.TEXT -> {
                        val text = parser.text?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            val joined = path.joinToString("/")
                            when {
                                joined == "project/groupId" -> groupId = text
                                joined == "project/artifactId" -> artifactId = text
                                joined == "project/version" -> version = text
                                joined == "project/packaging" -> packaging = text
                                joined == "project/parent/groupId" -> parentG = text
                                joined == "project/parent/artifactId" -> parentA = text
                                joined == "project/parent/version" -> parentV = text
                                joined.startsWith("project/properties/") && path.size == 3 -> {
                                    props[path[2]] = text
                                }
                                joined == "project/dependencies/dependency/groupId" ||
                                    joined == "project/dependencyManagement/dependencies/dependency/groupId" -> curDepG = text
                                joined == "project/dependencies/dependency/artifactId" ||
                                    joined == "project/dependencyManagement/dependencies/dependency/artifactId" -> curDepA = text
                                joined == "project/dependencies/dependency/version" ||
                                    joined == "project/dependencyManagement/dependencies/dependency/version" -> curDepV = text
                                joined == "project/dependencies/dependency/scope" ||
                                    joined == "project/dependencyManagement/dependencies/dependency/scope" -> curDepScope = text
                                joined == "project/dependencies/dependency/optional" ||
                                    joined == "project/dependencyManagement/dependencies/dependency/optional" -> curDepOpt = text.equals("true", true)
                                joined == "project/dependencies/dependency/type" ||
                                    joined == "project/dependencyManagement/dependencies/dependency/type" -> curDepType = text
                                joined.endsWith("/exclusions/exclusion/groupId") -> curExclG = text
                                joined.endsWith("/exclusions/exclusion/artifactId") -> curExclA = text
                                joined == "project/distributionManagement/relocation/groupId" -> relocG = text
                                joined == "project/distributionManagement/relocation/artifactId" -> relocA = text
                                joined == "project/distributionManagement/relocation/version" -> relocV = text
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val joined = path.joinToString("/")
                        if (joined.endsWith("/exclusions/exclusion")) {
                            if (curExclG.isNotEmpty() || curExclA.isNotEmpty()) {
                                curExclusions.add(Exclusion(curExclG.ifEmpty { "*" }, curExclA.ifEmpty { "*" }))
                            }
                        } else if (joined == "project/dependencies/dependency") {
                            if (!curDepOpt && curDepG.isNotEmpty() && curDepA.isNotEmpty()) {
                                val scope = Scope.fromString(curDepScope)
                                if (scope != Scope.TEST) {
                                    deps.add(
                                        DependencyRequest(
                                            groupId = curDepG,
                                            artifactId = curDepA,
                                            versionConstraint = curDepV,
                                            scope = scope,
                                            exclusions = curExclusions.toList()
                                        )
                                    )
                                }
                            }
                        } else if (joined == "project/dependencyManagement/dependencies/dependency") {
                            if (curDepG.isNotEmpty() && curDepA.isNotEmpty()) {
                                val isBom = curDepScope.equals("import", true) && curDepType.equals("pom", true)
                                depMgmt.add(
                                    DependencyRequest(
                                        groupId = curDepG,
                                        artifactId = curDepA,
                                        versionConstraint = curDepV,
                                        scope = if (isBom) Scope.PROVIDED else Scope.fromString(curDepScope),
                                        exclusions = curExclusions.toList(),
                                        requestedBy = if (isBom) "bom-import" else "dependencyManagement"
                                    )
                                )
                            }
                        } else if (joined == "project/distributionManagement/relocation") {
                            if (relocG.isNotEmpty() || relocA.isNotEmpty()) {
                                relocated = Triple(
                                    relocG.ifEmpty { groupId.ifEmpty { defaultGroup } },
                                    relocA.ifEmpty { artifactId.ifEmpty { defaultArtifact } },
                                    relocV.ifEmpty { version.ifEmpty { defaultVersion } }
                                )
                            }
                        }
                        if (path.isNotEmpty()) path.removeAt(path.lastIndex)
                    }
                }
                event = parser.next()
            }
        }

        val effG = groupId.ifEmpty { parentG.ifEmpty { defaultGroup } }
        val effA = artifactId.ifEmpty { defaultArtifact }
        val effV = version.ifEmpty { parentV.ifEmpty { defaultVersion } }
        val effPackaging = packaging.ifEmpty { "jar" }
        val parentTriple = if (parentG.isNotEmpty() && parentA.isNotEmpty() && parentV.isNotEmpty()) {
            Triple(parentG, parentA, parentV)
        } else null

        return ParsedPom(
            groupId = effG,
            artifactId = effA,
            version = effV,
            packaging = effPackaging,
            parent = parentTriple,
            properties = props,
            dependencyManagement = depMgmt,
            dependencies = deps,
            relocatedTo = relocated
        )
    }

    companion object {
        private val PROPERTY_REGEX = Regex("""\$\{([^}]+)\}""")
    }
}

object CapabilityResolver {
    private val KNOWN_EQUIVALENTS = mapOf(
        "androidx.collection:collection-jvm" to "androidx.collection:collection",
        "androidx.lifecycle:lifecycle-common-java8" to "androidx.lifecycle:lifecycle-common",
        "org.jetbrains.kotlin:kotlin-stdlib-jdk7" to "org.jetbrains.kotlin:kotlin-stdlib",
        "org.jetbrains.kotlin:kotlin-stdlib-jdk8" to "org.jetbrains.kotlin:kotlin-stdlib"
    )

    fun canonicalizeKey(groupId: String, artifactId: String): String {
        val raw = "$groupId:$artifactId"
        return KNOWN_EQUIVALENTS[raw] ?: raw
    }

    fun shouldSkipDummyArtifact(groupId: String, artifactId: String, version: String): Boolean {
        return groupId == "com.google.guava" &&
            artifactId == "listenablefuture" &&
            version.contains("empty-to-avoid-conflict")
    }
}

class GraphResolver(
    private val moduleCache: ModuleCacheManager,
    private val pomParser: PomParser,
    private val targetMinSdk: Int = 24
) {
    suspend fun resolve(roots: List<DependencyRequest>): ResolutionGraph {
        val requestedVersionsByGa = LinkedHashMap<String, MutableList<Pair<String, Scope>>>()
        val activeExclusions = ConcurrentHashMap<String, MutableSet<Exclusion>>()
        val warnings = mutableListOf<String>()
        val resolvedMap = LinkedHashMap<String, ResolvedArtifact>()

        val queue = ArrayDeque<DependencyRequest>()
        roots.forEach { queue.addLast(it) }
        val processedNodes = mutableSetOf<String>()

        while (queue.isNotEmpty()) {
            val req = queue.removeFirst()
            if (CapabilityResolver.shouldSkipDummyArtifact(req.groupId, req.artifactId, req.versionConstraint)) {
                continue
            }
            val ga = req.groupArtifactKey
            val list = requestedVersionsByGa.getOrPut(ga) { mutableListOf() }

            var targetVersion = req.versionConstraint.trim()
            if (VersionRangeResolver.isRange(targetVersion)) {
                val metaXml = moduleCache.fetchMavenMetadata(req.groupId, req.artifactId)
                if (metaXml != null) {
                    val meta = MavenMetadataParser.parse(metaXml)
                    targetVersion = VersionRangeResolver.selectBest(meta.versions, targetVersion)
                        ?: meta.release ?: meta.latest ?: targetVersion.trim('[', ']', '(', ')').split(',')[0].trim()
                }
            }
            if (targetVersion.isEmpty()) continue
            list.add(targetVersion to req.scope)

            val nodeKey = "$ga:$targetVersion:${req.scope.name}"
            if (!processedNodes.add(nodeKey)) continue

            val modulePair = moduleCache.fetchGradleModule(req.groupId, req.artifactId, targetVersion)
            val parsedModule = modulePair?.first?.let { GradleModuleParser.parse(it) }
            val bestVariant = parsedModule?.bestVariantForSdk(targetMinSdk, preferRuntime = (req.scope != Scope.PROVIDED))

            val pomPair = pomParser.parseWithParentChain(req.groupId, req.artifactId, targetVersion, targetMinSdk)
            val pom = pomPair?.first

            if (pom?.relocatedTo != null) {
                val (rg, ra, rv) = pom.relocatedTo
                queue.addLast(req.copy(groupId = rg, artifactId = ra, versionConstraint = rv))
                continue
            }

            val repoUrl = modulePair?.second ?: pomPair?.second ?: RepositoryManager.DEFAULT_REPOSITORIES.first().baseUrl
            val pkg = when {
                bestVariant?.files?.any { it.name.endsWith(".aar") } == true -> ArtifactType.AAR
                bestVariant?.files?.any { it.name.endsWith(".jar") } == true -> ArtifactType.JAR
                pom != null -> ArtifactType.fromPackaging(pom.packaging)
                else -> ArtifactType.JAR
            }

            val childDeps: List<DependencyRequest> = when {
                bestVariant != null && bestVariant.dependencies.isNotEmpty() -> {
                    bestVariant.dependencies.map { gd ->
                        DependencyRequest(
                            groupId = gd.group,
                            artifactId = gd.module,
                            versionConstraint = gd.constraint.effectiveConstraint(),
                            scope = if (req.scope == Scope.PROVIDED) Scope.PROVIDED else Scope.COMPILE,
                            exclusions = (req.exclusions + gd.excludes).distinct(),
                            isTransitive = true,
                            requestedBy = "$ga:$targetVersion"
                        )
                    }
                }
                pom != null -> pom.dependencies.map { child ->
                    child.copy(
                        scope = if (req.scope == Scope.PROVIDED) Scope.PROVIDED else child.scope,
                        exclusions = (req.exclusions + child.exclusions).distinct()
                    )
                }
                else -> {
                    warnings.add("Metadata missing for $ga:$targetVersion; attempting direct binary resolution.")
                    emptyList()
                }
            }

            if (pkg != ArtifactType.POM) {
                resolvedMap[nodeKey] = ResolvedArtifact(
                    groupId = req.groupId,
                    artifactId = req.artifactId,
                    version = targetVersion,
                    type = pkg,
                    scope = req.scope,
                    repositoryUrl = repoUrl,
                    transitiveDeps = childDeps,
                    isProvidedOnly = (req.scope == Scope.PROVIDED)
                )
            }

            if (req.isTransitive) {
                childDeps.forEach { child ->
                    val excluded = req.exclusions.any { it.matches(child.groupId, child.artifactId) }
                    if (!excluded) {
                        queue.addLast(child)
                    }
                }
            }
        }

        // Pass 2: Select winning version per group:artifact (HIGHEST_WINS), preserve non-provided if mixed
        val conflicts = mutableListOf<VersionConflict>()
        val selectedByGa = LinkedHashMap<String, ResolvedArtifact>()

        val grouped = resolvedMap.values.groupBy { it.groupArtifactKey }
        grouped.forEach { (ga, artifacts) ->
            val versions = artifacts.map { it.version }.distinct()
            val winnerVersion = versions.maxWithOrNull { a, b -> MavenVersion(a).compareTo(MavenVersion(b)) }
                ?: artifacts.first().version
            if (versions.size > 1) {
                val parts = ga.split(":")
                conflicts.add(
                    VersionConflict(
                        groupId = parts.getOrElse(0) { "" },
                        artifactId = parts.getOrElse(1) { "" },
                        requestedVersions = versions,
                        selectedVersion = winnerVersion,
                        strategy = "HIGHEST_WINS"
                    )
                )
            }
            val candidates = artifacts.filter { it.version == winnerVersion }
            val anyNonProvided = candidates.any { !it.isProvidedOnly }
            val chosen = candidates.firstOrNull { !it.isProvidedOnly } ?: candidates.first()
            selectedByGa[ga] = chosen.copy(isProvidedOnly = !anyNonProvided)
        }

        return ResolutionGraph(
            rootRequests = roots,
            resolvedArtifacts = selectedByGa.values.toList(),
            conflicts = conflicts,
            warnings = warnings
        )
    }
}

class CachedGraphResolver(
    private val graphResolver: GraphResolver,
    private val cacheStore: GraphCacheStore,
    private val repositoryManager: RepositoryManager,
    private val targetMinSdk: Int
) {
    suspend fun resolve(roots: List<DependencyRequest>, useCache: Boolean = true): ResolutionGraph {
        if (roots.isEmpty()) return ResolutionGraph(emptyList(), emptyList(), emptyList())
        val key = GraphCacheKey(
            requests = roots.map { "${it.coordinate}:${it.scope.name}" },
            minSdk = targetMinSdk,
            repos = repositoryManager.getRepositories().map { it.baseUrl }
        )
        if (useCache) {
            cacheStore.get(key)?.let { cached ->
                AppAgentLogger.i("GraphResolver", "Dependency graph cache HIT (${cached.artifacts.size} artifacts)")
                return ResolutionGraph(roots, cached.artifacts, cached.conflicts, cached.warnings)
            }
        }
        val graph = graphResolver.resolve(roots)
        if (useCache && graph.resolvedArtifacts.isNotEmpty()) {
            cacheStore.put(key, graph)
        }
        return graph
    }
}

class ArtifactDownloader(
    private val cache: DependencyCache,
    private val fetcher: HttpFetcherResilient,
    private val repositoryManager: RepositoryManager,
    private val verification: VerificationMetadata
) {
    private val semaphore = Semaphore(4)

    suspend fun downloadAll(
        graph: ResolutionGraph,
        onProgress: (String) -> Unit = {}
    ): ResolutionResult = coroutineScope {
        var downloaded = 0
        var cached = 0
        val failed = mutableListOf<String>()
        val finalArtifacts = mutableListOf<ResolvedArtifact>()

        val jobs = graph.resolvedArtifacts.map { artifact ->
            async {
                semaphore.withPermit {
                    resolveSingleArtifact(artifact, onProgress)
                }
            }
        }

        jobs.awaitAll().forEach { (updated, wasCached, err) ->
            if (updated != null) {
                finalArtifacts.add(updated)
                if (wasCached) cached++ else downloaded++
            } else if (err != null) {
                failed.add(err)
            }
        }

        ResolutionResult(
            success = failed.isEmpty(),
            graph = graph.copy(resolvedArtifacts = finalArtifacts),
            downloadedCount = downloaded,
            cachedCount = cached,
            failedCoordinates = failed,
            errorMessage = if (failed.isEmpty()) null else "Failed to download ${failed.size} artifact(s): ${failed.joinToString()}"
        )
    }

    private suspend fun resolveSingleArtifact(
        artifact: ResolvedArtifact,
        onProgress: (String) -> Unit
    ): Triple<ResolvedArtifact?, Boolean, String?> {
        val typesToTry = listOf(artifact.type, if (artifact.type == ArtifactType.AAR) ArtifactType.JAR else ArtifactType.AAR)

        for (type in typesToTry) {
            val cachedFile = cache.getCachedArtifact(artifact.groupId, artifact.artifactId, artifact.version, type)
            if (cachedFile != null && isValidZipArchive(cachedFile)) {
                verification.verifyOrRecord(artifact.coordinate, cachedFile)
                return Triple(artifact.copy(type = type, localPath = cachedFile.absolutePath), true, null)
            }
        }

        onProgress("Downloading ${artifact.coordinate}...")
        val repos = repositoryManager.getRepositories().sortedBy {
            if (it.baseUrl == artifact.repositoryUrl) -1 else it.priority
        }

        for (type in typesToTry) {
            val target = cache.layout.artifactFile(artifact.groupId, artifact.artifactId, artifact.version, type)
            for (repo in repos) {
                val url = repo.binaryUrl(artifact.groupId, artifact.artifactId, artifact.version, type)
                val ok = runCatching {
                    fetcher.downloadToFile(url, target)
                    isValidZipArchive(target)
                }.getOrDefault(false)
                if (ok && target.exists() && target.length() > 0) {
                    verification.verifyOrRecord(artifact.coordinate, target)
                    return Triple(
                        artifact.copy(type = type, repositoryUrl = repo.baseUrl, localPath = target.absolutePath),
                        false,
                        null
                    )
                } else {
                    if (target.exists()) target.delete()
                }
            }
        }
        return Triple(null, false, artifact.coordinate)
    }

    private fun isValidZipArchive(file: File): Boolean {
        if (!file.exists() || file.length() < 4) return false
        return runCatching {
            file.inputStream().use { input ->
                val header = ByteArray(4)
                val read = input.read(header)
                read == 4 &&
                    header[0] == 0x50.toByte() &&
                    header[1] == 0x4B.toByte() &&
                    (header[2] == 0x03.toByte() || header[2] == 0x05.toByte())
            }
        }.getOrDefault(false)
    }
}
