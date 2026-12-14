package com.example.appagent.dependency

import com.example.appagent.logger.AppAgentLogger
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.StringWriter
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

data class ExtractedAar(
    val coordinate: String,
    val packageName: String,
    val extractDir: File,
    val classesJars: List<File>,
    val resDir: File?,
    val assetsDir: File?,
    val jniDir: File?,
    val manifestFile: File?,
    val rTxtFile: File?,
    val proguardFile: File?
)

object AarExtractor {
    fun extract(aarFile: File, outputDir: File, coordinate: String): ExtractedAar {
        val marker = File(outputDir, ".extracted.ok")
        if (!marker.exists()) {
            outputDir.deleteRecursively()
            outputDir.mkdirs()
            val canonicalOut = outputDir.canonicalPath
            ZipInputStream(FileInputStream(aarFile)).use { zis ->
                var entry = zis.nextEntry
                val buf = ByteArray(16 * 1024)
                while (entry != null) {
                    val dest = File(outputDir, entry.name)
                    if (!dest.canonicalPath.startsWith(canonicalOut + File.separator) &&
                        dest.canonicalPath != canonicalOut
                    ) {
                        throw SecurityException("Zip slip detected in AAR: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        dest.mkdirs()
                    } else {
                        dest.parentFile?.mkdirs()
                        FileOutputStream(dest).use { fos ->
                            var read: Int
                            while (zis.read(buf).also { read = it } != -1) {
                                fos.write(buf, 0, read)
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            marker.writeText(coordinate, Charsets.UTF_8)
        }

        val classesJars = mutableListOf<File>()
        val mainClassesJar = File(outputDir, "classes.jar")
        if (mainClassesJar.exists() && mainClassesJar.length() > 0) classesJars.add(mainClassesJar)
        val libsDir = File(outputDir, "libs")
        if (libsDir.exists() && libsDir.isDirectory) {
            libsDir.listFiles { f -> f.isFile && f.extension.equals("jar", true) }
                ?.forEach { classesJars.add(it) }
        }

        val manifestFile = File(outputDir, "AndroidManifest.xml").takeIf { it.exists() }
        val pkgName = manifestFile?.let { readManifestPackage(it) }.orEmpty()
        val resDir = File(outputDir, "res").takeIf { it.exists() && it.isDirectory }
        val assetsDir = File(outputDir, "assets").takeIf { it.exists() && it.isDirectory }
        val jniDir = File(outputDir, "jni").takeIf { it.exists() && it.isDirectory }
        val rTxtFile = File(outputDir, "R.txt").takeIf { it.exists() && it.length() > 0 }
        val proguardFile = File(outputDir, "proguard.txt").takeIf { it.exists() && it.length() > 0 }

        return ExtractedAar(
            coordinate = coordinate,
            packageName = pkgName,
            extractDir = outputDir,
            classesJars = classesJars,
            resDir = resDir,
            assetsDir = assetsDir,
            jniDir = jniDir,
            manifestFile = manifestFile,
            rTxtFile = rTxtFile,
            proguardFile = proguardFile
        )
    }

    fun readManifestPackage(manifestFile: File): String {
        return runCatching {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifestFile)
            doc.documentElement.getAttribute("package").trim()
        }.getOrDefault("")
    }
}

object LibraryRGeneratorV3 {
    private data class RSymbol(
        val type: String,
        val name: String,
        val value: String,
        val isArray: Boolean
    )

    fun generateForLibraries(
        appRJavaDir: File,
        appPackageName: String,
        libraries: List<ExtractedAar>,
        outputSrcDir: File
    ): Int {
        val appValues = parseRJavaIds(appRJavaDir, appPackageName)
        var generatedFiles = 0
        val byPackage = libraries.filter { it.packageName.isNotBlank() && it.packageName != appPackageName }
            .groupBy { it.packageName }

        byPackage.forEach { (pkg, aars) ->
            val byType = LinkedHashMap<String, LinkedHashMap<String, RSymbol>>()
            aars.forEach { aar ->
                val rTxt = aar.rTxtFile ?: return@forEach
                rTxt.readLines(Charsets.UTF_8).forEach { rawLine ->
                    val line = rawLine.trim()
                    if (line.isEmpty()) return@forEach
                    val parts = line.split(Regex("\\s+"), limit = 4)
                    if (parts.size < 4) return@forEach
                    val javaType = parts[0]
                    val resType = parts[1]
                    val symName = parts[2]
                    val rawVal = parts[3]

                    val typeMap = byType.getOrPut(resType) { LinkedHashMap() }
                    if (javaType == "int[]") {
                        val resolvedArray = resolveStyleableArray(rawVal, symName, appValues)
                        typeMap[symName] = RSymbol(resType, symName, resolvedArray, true)
                    } else if (javaType == "int") {
                        val resolved = resolveScalarValue(resType, symName, rawVal, appValues)
                        typeMap[symName] = RSymbol(resType, symName, resolved, false)
                    }
                }
            }

            if (byType.isNotEmpty()) {
                writeLibraryRJava(outputSrcDir, pkg, byType)
                generatedFiles++
            }
        }
        return generatedFiles
    }

    private fun parseRJavaIds(rJavaRoot: File, appPkg: String): Map<String, String> {
        val map = HashMap<String, String>()
        val rFile = File(rJavaRoot, "${appPkg.replace('.', '/')}/R.java")
        if (!rFile.exists()) return map
        val content = runCatching { rFile.readText(Charsets.UTF_8) }.getOrNull() ?: return map
        val classRegex = Regex("""public\s+static\s+final\s+class\s+(\w+)\s*\{([\s\S]*?)\}""")
        val fieldRegex = Regex("""public\s+static\s+(?:final\s+)?int\s+(\w+)\s*=\s*(0x[0-9a-fA-F]+|\d+)\s*;""")
        val arrRegex = Regex("""public\s+static\s+(?:final\s+)?int\[\]\s+(\w+)\s*=\s*\{([^}]*)\}\s*;""")

        classRegex.findAll(content).forEach { clsMatch ->
            val type = clsMatch.groupValues[1]
            val body = clsMatch.groupValues[2]
            fieldRegex.findAll(body).forEach { fm ->
                map["$type:${fm.groupValues[1]}"] = fm.groupValues[2]
            }
            arrRegex.findAll(body).forEach { am ->
                map["$type[]:${am.groupValues[1]}"] = "{${am.groupValues[2].trim()}}"
            }
        }
        return map
    }

    private fun resolveScalarValue(
        resType: String,
        symName: String,
        fallback: String,
        appValues: Map<String, String>
    ): String {
        appValues["$resType:$symName"]?.let { return it }
        if (resType == "styleable") {
            val underscoreIdx = symName.lastIndexOf('_')
            if (underscoreIdx > 0) {
                appValues["styleable:$symName"]?.let { return it }
            }
        }
        return fallback
    }

    private fun resolveStyleableArray(
        rawArray: String,
        symName: String,
        appValues: Map<String, String>
    ): String {
        return appValues["styleable[]:$symName"] ?: rawArray
    }

    private fun writeLibraryRJava(
        outputSrcDir: File,
        pkg: String,
        byType: Map<String, Map<String, RSymbol>>
    ) {
        val outFile = File(outputSrcDir, "${pkg.replace('.', '/')}/R.java")
        outFile.parentFile?.mkdirs()
        val sb = StringBuilder()
        sb.appendLine("/* AUTO-GENERATED LIBRARY R CLASS (non-final) */")
        sb.appendLine("package $pkg;")
        sb.appendLine()
        sb.appendLine("public final class R {")
        byType.forEach { (resType, syms) ->
            sb.appendLine("    public static final class $resType {")
            syms.values.forEach { sym ->
                if (sym.isArray) {
                    sb.appendLine("        public static int[] ${sym.name} = ${sym.value};")
                } else {
                    sb.appendLine("        public static int ${sym.name} = ${sym.value};")
                }
            }
            sb.appendLine("    }")
        }
        sb.appendLine("}")
        outFile.writeText(sb.toString(), Charsets.UTF_8)
    }
}

object XmlDomHelper {
    fun parse(file: File): Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        return factory.newDocumentBuilder().parse(file)
    }

    fun write(doc: Document, target: File) {
        target.parentFile?.mkdirs()
        val transformer = TransformerFactory.newInstance().newTransformer().apply {
            setOutputProperty(OutputKeys.INDENT, "yes")
            setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            setOutputProperty(OutputKeys.STANDALONE, "no")
            setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "4")
        }
        val sw = StringWriter()
        transformer.transform(DOMSource(doc), StreamResult(sw))
        val normalized = sw.toString()
            .replace(Regex("""<\?xml[^?]*\?>\s*"""), "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        target.writeText(normalized, Charsets.UTF_8)
    }
}

object ExportedAttributeEnforcer {
    private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    private val COMPONENT_TAGS = setOf("activity", "activity-alias", "service", "receiver")

    fun enforce(doc: Document, targetSdk: Int) {
        if (targetSdk < 31) return
        val app = findFirstChild(doc.documentElement, "application") ?: return
        val children = app.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node !is Element || node.tagName !in COMPONENT_TAGS) continue
            val hasExported = node.hasAttributeNS(ANDROID_NS, "exported") || node.hasAttribute("android:exported")
            if (hasExported) continue
            val filters = childElements(node, "intent-filter")
            if (filters.isNotEmpty()) {
                val isLauncher = filters.any { hasMainLauncher(it) }
                node.setAttributeNS(ANDROID_NS, "android:exported", if (isLauncher) "true" else "false")
            }
        }
    }

    private fun hasMainLauncher(intentFilter: Element): Boolean {
        var hasMain = false
        var hasLauncher = false
        childElements(intentFilter, "action").forEach { a ->
            val name = a.getAttributeNS(ANDROID_NS, "name").ifEmpty { a.getAttribute("android:name") }
            if (name == "android.intent.action.MAIN") hasMain = true
        }
        childElements(intentFilter, "category").forEach { c ->
            val name = c.getAttributeNS(ANDROID_NS, "name").ifEmpty { c.getAttribute("android:name") }
            if (name == "android.intent.category.LAUNCHER") hasLauncher = true
        }
        return hasMain && hasLauncher
    }

    private fun findFirstChild(parent: Element, tag: String): Element? {
        val list = parent.childNodes
        for (i in 0 until list.length) {
            val n = list.item(i)
            if (n is Element && n.tagName == tag) return n
        }
        return null
    }

    private fun childElements(parent: Element, tag: String): List<Element> {
        val out = mutableListOf<Element>()
        val list = parent.childNodes
        for (i in 0 until list.length) {
            val n = list.item(i)
            if (n is Element && n.tagName == tag) out.add(n)
        }
        return out
    }
}

object ManifestMergerV2 {
    private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    private const val TOOLS_NS = "http://schemas.android.com/tools"

    fun merge(
        appManifest: File,
        libraryManifests: List<File>,
        outputManifest: File,
        packageName: String,
        minSdk: Int,
        targetSdk: Int,
        versionCode: Int,
        versionName: String
    ) {
        val appDoc = XmlDomHelper.parse(appManifest)
        val root = appDoc.documentElement
        root.setAttribute("package", packageName)
        if (!root.hasAttribute("xmlns:android")) {
            root.setAttribute("xmlns:android", ANDROID_NS)
        }
        if (!root.hasAttribute("xmlns:tools")) {
            root.setAttribute("xmlns:tools", TOOLS_NS)
        }
        root.setAttributeNS(ANDROID_NS, "android:versionCode", versionCode.toString())
        root.setAttributeNS(ANDROID_NS, "android:versionName", versionName)

        // Ensure uses-sdk matches build settings
        val existingSdk = directChildElements(root, "uses-sdk").firstOrNull()
        val sdkElem = existingSdk ?: appDoc.createElement("uses-sdk").also {
            root.insertBefore(it, root.firstChild)
        }
        sdkElem.setAttributeNS(ANDROID_NS, "android:minSdkVersion", minSdk.toString())
        sdkElem.setAttributeNS(ANDROID_NS, "android:targetSdkVersion", targetSdk.toString())

        val appElem = directChildElements(root, "application").firstOrNull()
            ?: appDoc.createElement("application").also { root.appendChild(it) }

        expandRelativeNames(appElem, packageName)

        val seenPermissions = directChildElements(root, "uses-permission")
            .mapNotNull { attrName(it) }
            .toMutableSet()

        val seenQueries = directChildElements(root, "queries").isNotEmpty()
        var mergedAppComponents = collectComponentKeys(appElem)

        libraryManifests.forEach { libFile ->
            if (!libFile.exists()) return@forEach
            val libDoc = runCatching { XmlDomHelper.parse(libFile) }.getOrNull() ?: return@forEach
            val libRoot = libDoc.documentElement
            val libPkg = libRoot.getAttribute("package").ifBlank { packageName }

            // Merge top-level uses-permission / uses-feature
            directChildElements(libRoot, "uses-permission").forEach { perm ->
                val name = attrName(perm)
                if (!name.isNullOrBlank() && seenPermissions.add(name)) {
                    val imported = appDoc.importNode(perm, true) as Element
                    replacePlaceholders(imported, packageName)
                    root.insertBefore(imported, appElem)
                }
            }
            if (!seenQueries) {
                directChildElements(libRoot, "queries").forEach { q ->
                    val imported = appDoc.importNode(q, true) as Element
                    replacePlaceholders(imported, packageName)
                    root.insertBefore(imported, appElem)
                }
            }

            // Merge application child components
            val libApp = directChildElements(libRoot, "application").firstOrNull() ?: return@forEach
            expandRelativeNames(libApp, libPkg)

            val children = libApp.childNodes
            for (i in 0 until children.length) {
                val node = children.item(i)
                if (node !is Element) continue
                val toolsNode = node.getAttributeNS(TOOLS_NS, "node").ifEmpty { node.getAttribute("tools:node") }
                if (toolsNode == "remove") continue
                val key = "${node.tagName}:${attrName(node) ?: node.textContent.hashCode()}"
                if (key in mergedAppComponents) {
                    if (toolsNode == "replace") {
                        removeChildByKey(appElem, node.tagName, attrName(node))
                        val imported = appDoc.importNode(node, true) as Element
                        replacePlaceholders(imported, packageName)
                        appElem.appendChild(imported)
                    }
                    continue
                }
                mergedAppComponents.add(key)
                val imported = appDoc.importNode(node, true) as Element
                replacePlaceholders(imported, packageName)
                appElem.appendChild(imported)
            }
        }

        // Remove any ProcessLifecycleInitializer if InitializationProvider isn't present
        val hasInitProvider = directChildElements(appElem, "provider").any {
            attrName(it) == "androidx.startup.InitializationProvider"
        }
        if (!hasInitProvider) {
            directChildElements(appElem, "meta-data")
                .filter { attrName(it)?.contains("ProcessLifecycleInitializer") == true }
                .forEach { appElem.removeChild(it) }
        }

        replacePlaceholders(root, packageName)
        ExportedAttributeEnforcer.enforce(appDoc, targetSdk)
        XmlDomHelper.write(appDoc, outputManifest)
    }

    private fun expandRelativeNames(container: Element, pkg: String) {
        val list = container.childNodes
        for (i in 0 until list.length) {
            val n = list.item(i)
            if (n !is Element) continue
            val raw = n.getAttributeNS(ANDROID_NS, "name").ifEmpty { n.getAttribute("android:name") }
            if (raw.startsWith(".") && pkg.isNotBlank()) {
                n.setAttributeNS(ANDROID_NS, "android:name", "$pkg$raw")
            }
        }
    }

    private fun replacePlaceholders(element: Element, pkg: String) {
        val attrs = element.attributes
        for (i in 0 until attrs.length) {
            val attr = attrs.item(i)
            val v = attr.nodeValue ?: continue
            if (v.contains("\${applicationId}") || v.contains("\${packageName}")) {
                attr.nodeValue = v.replace("\${applicationId}", pkg).replace("\${packageName}", pkg)
            }
        }
        val children = element.childNodes
        for (i in 0 until children.length) {
            val c = children.item(i)
            if (c is Element) replacePlaceholders(c, pkg)
        }
    }

    private fun collectComponentKeys(appElem: Element): MutableSet<String> {
        val keys = mutableSetOf<String>()
        val list = appElem.childNodes
        for (i in 0 until list.length) {
            val n = list.item(i)
            if (n is Element) {
                keys.add("${n.tagName}:${attrName(n) ?: n.textContent.hashCode()}")
            }
        }
        return keys
    }

    private fun removeChildByKey(appElem: Element, tagName: String, nameAttr: String?) {
        if (nameAttr == null) return
        val toRemove = directChildElements(appElem, tagName).filter { attrName(it) == nameAttr }
        toRemove.forEach { appElem.removeChild(it) }
    }

    private fun attrName(e: Element): String? =
        e.getAttributeNS(ANDROID_NS, "name").ifEmpty { e.getAttribute("android:name") }.takeIf { it.isNotEmpty() }

    private fun directChildElements(parent: Element, tag: String): List<Element> {
        val list = mutableListOf<Element>()
        val cn = parent.childNodes
        for (i in 0 until cn.length) {
            val n = cn.item(i)
            if (n is Element && n.tagName == tag) list.add(n)
        }
        return list
    }
}

object StyleThemeMerger {
    /**
     * Merges duplicate <style>, <declare-styleable>, and <resources> item definitions inside values* folders
     * BEFORE ResourceQualifierMerger consolidates directories so AAPT2 does not see duplicate style declarations.
     */
    fun mergeAll(resDirsInOrder: List<File>, outputResDir: File) {
        outputResDir.mkdirs()
        val valuesQualifiers = linkedSetOf<String>()
        resDirsInOrder.forEach { dir ->
            dir.listFiles { f -> f.isDirectory && f.name.startsWith("values") }
                ?.forEach { valuesQualifiers.add(it.name) }
        }

        valuesQualifiers.forEach { qual ->
            val mergedResources = LinkedHashMap<String, Element>()
            val mergedStyles = LinkedHashMap<String, Element>()
            val outValuesDir = File(outputResDir, qual).apply { mkdirs() }
            val targetDoc = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument()
            val rootResources = targetDoc.createElement("resources")
            rootResources.setAttribute("xmlns:tools", "http://schemas.android.com/tools")
            targetDoc.appendChild(rootResources)

            resDirsInOrder.forEach { resDir ->
                val qualDir = File(resDir, qual)
                if (!qualDir.exists() || !qualDir.isDirectory) return@forEach
                qualDir.listFiles { f -> f.isFile && f.extension.equals("xml", true) }
                    ?.sortedBy { it.name }
                    ?.forEach { xmlFile ->
                        val doc = runCatching { XmlDomHelper.parse(xmlFile) }.getOrNull() ?: return@forEach
                        val children = doc.documentElement.childNodes
                        for (i in 0 until children.length) {
                            val node = children.item(i)
                            if (node !is Element) continue
                            val tag = node.tagName
                            val name = node.getAttribute("name")
                            when {
                                tag == "style" && name.isNotBlank() -> {
                                    val existing = mergedStyles[name]
                                    if (existing == null) {
                                        mergedStyles[name] = targetDoc.importNode(node, true) as Element
                                    } else {
                                        val parentAttr = node.getAttribute("parent")
                                        if (parentAttr.isNotBlank()) existing.setAttribute("parent", parentAttr)
                                        val items = node.childNodes
                                        for (j in 0 until items.length) {
                                            val item = items.item(j)
                                            if (item is Element && item.tagName == "item") {
                                                val itemName = item.getAttribute("name")
                                                replaceOrAppendStyleItem(existing, targetDoc, item, itemName)
                                            }
                                        }
                                    }
                                }
                                tag == "eat-comment" || tag == "skip" -> Unit
                                name.isNotBlank() -> {
                                    val key = "$tag:$name"
                                    mergedResources[key] = targetDoc.importNode(node, true) as Element
                                }
                            }
                        }
                    }
            }

            mergedResources.values.forEach { rootResources.appendChild(it) }
            mergedStyles.values.forEach { rootResources.appendChild(it) }
            if (rootResources.hasChildNodes()) {
                XmlDomHelper.write(targetDoc, File(outValuesDir, "values.xml"))
            }
        }
    }

    private fun replaceOrAppendStyleItem(styleElem: Element, doc: Document, newItem: Element, itemName: String) {
        val children = styleElem.childNodes
        for (i in 0 until children.length) {
            val existing = children.item(i)
            if (existing is Element && existing.tagName == "item" && existing.getAttribute("name") == itemName) {
                styleElem.replaceChild(doc.importNode(newItem, true), existing)
                return
            }
        }
        styleElem.appendChild(doc.importNode(newItem, true))
    }
}

object ResourceQualifierMerger {
    /**
     * Merges non-values resource folders (layout, drawable, mipmap, xml, anim, raw, etc.)
     * in priority order (libraries first, app last). StyleThemeMerger handles values*.
     */
    fun merge(resDirsInOrder: List<File>, outputResDir: File) {
        outputResDir.deleteRecursively()
        outputResDir.mkdirs()

        // Step 1: Merge values* via StyleThemeMerger
        StyleThemeMerger.mergeAll(resDirsInOrder, outputResDir)

        // Step 2: Copy non-values resource folders in order so app overrides libraries
        resDirsInOrder.forEach { resDir ->
            if (!resDir.exists() || !resDir.isDirectory) return@forEach
            resDir.listFiles { f -> f.isDirectory && !f.name.startsWith("values") }
                ?.forEach { folder ->
                    val destFolder = File(outputResDir, folder.name).apply { mkdirs() }
                    folder.listFiles { f -> f.isFile }?.forEach { file ->
                        val destFile = File(destFolder, file.name)
                        file.copyTo(destFile, overwrite = true)
                    }
                }
        }
    }
}

object AssetsMerger {
    fun merge(assetsDirsInOrder: List<File>, outputAssetsDir: File) {
        outputAssetsDir.deleteRecursively()
        outputAssetsDir.mkdirs()
        assetsDirsInOrder.forEach { dir ->
            if (!dir.exists() || !dir.isDirectory) return@forEach
            dir.walkTopDown().filter { it.isFile }.forEach { src ->
                val rel = src.relativeTo(dir).path
                val dst = File(outputAssetsDir, rel)
                dst.parentFile?.mkdirs()
                src.copyTo(dst, overwrite = true)
            }
        }
    }
}

object NativeLibsPacker {
    fun collectNativeLibs(
        projectJniLibsDir: File?,
        aarJniDirs: List<File>,
        outputJniDir: File
    ): Map<String, List<File>> {
        outputJniDir.deleteRecursively()
        outputJniDir.mkdirs()
        val result = LinkedHashMap<String, MutableList<File>>()
        val allDirs = buildList {
            addAll(aarJniDirs)
            if (projectJniLibsDir != null && projectJniLibsDir.exists()) add(projectJniLibsDir)
        }
        allDirs.forEach { jniRoot ->
            if (!jniRoot.exists() || !jniRoot.isDirectory) return@forEach
            jniRoot.listFiles { f -> f.isDirectory }?.forEach { abiDir ->
                val abi = abiDir.name
                val destAbi = File(outputJniDir, abi).apply { mkdirs() }
                abiDir.listFiles { f -> f.isFile && f.extension.equals("so", true) }?.forEach { soFile ->
                    val dst = File(destAbi, soFile.name)
                    soFile.copyTo(dst, overwrite = true)
                    result.getOrPut(abi) { mutableListOf() }.add(dst)
                }
            }
        }
        return result
    }
}

object ProguardRulesIntegrator {
    fun mergeRules(
        aarProguardFiles: List<File>,
        projectProguardFile: File?,
        generatedKeepRules: List<String>,
        outputRulesFile: File
    ): File {
        outputRulesFile.parentFile?.mkdirs()
        val sb = StringBuilder()
        sb.appendLine("# Merged ProGuard / R8 Rules")
        generatedKeepRules.forEach { sb.appendLine(it) }
        aarProguardFiles.forEach { file ->
            if (file.exists()) {
                sb.appendLine("# From AAR: ${file.parentFile?.name}")
                sb.appendLine(file.readText(Charsets.UTF_8))
                sb.appendLine()
            }
        }
        if (projectProguardFile != null && projectProguardFile.exists()) {
            sb.appendLine("# Project Rules")
            sb.appendLine(projectProguardFile.readText(Charsets.UTF_8))
        }
        outputRulesFile.writeText(sb.toString(), Charsets.UTF_8)
        return outputRulesFile
    }
}

object PackageRenamer {
    fun renamePackageInDirectory(javaRoot: File, oldPackage: String, newPackage: String) {
        if (oldPackage == newPackage || !javaRoot.exists()) return
        val oldDir = File(javaRoot, oldPackage.replace('.', '/'))
        val newDir = File(javaRoot, newPackage.replace('.', '/'))
        if (oldDir.exists() && oldDir.isDirectory) {
            newDir.mkdirs()
            oldDir.walkTopDown().filter { it.isFile }.forEach { file ->
                val rel = file.relativeTo(oldDir).path
                val dst = File(newDir, rel)
                dst.parentFile?.mkdirs()
                val updated = file.readText(Charsets.UTF_8).replace(oldPackage, newPackage)
                dst.writeText(updated, Charsets.UTF_8)
            }
            oldDir.deleteRecursively()
        }
        javaRoot.walkTopDown().filter { it.isFile && it.extension.equals("java", true) }.forEach { f ->
            val content = f.readText(Charsets.UTF_8)
            if (content.contains(oldPackage)) {
                f.writeText(content.replace(oldPackage, newPackage), Charsets.UTF_8)
            }
        }
    }
}

object StringsXmlEditor {
    fun updateAppName(stringsXmlFile: File, newAppName: String) {
        if (!stringsXmlFile.exists()) {
            stringsXmlFile.parentFile?.mkdirs()
            stringsXmlFile.writeText(
                """<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="app_name">${escapeXml(newAppName)}</string>
</resources>
""",
                Charsets.UTF_8
            )
            return
        }
        val doc = XmlDomHelper.parse(stringsXmlFile)
        val root = doc.documentElement
        val list = root.childNodes
        var updated = false
        for (i in 0 until list.length) {
            val n = list.item(i)
            if (n is Element && n.tagName == "string" && n.getAttribute("name") == "app_name") {
                n.textContent = newAppName
                updated = true
                break
            }
        }
        if (!updated) {
            val elem = doc.createElement("string")
            elem.setAttribute("name", "app_name")
            elem.textContent = newAppName
            root.appendChild(elem)
        }
        XmlDomHelper.write(doc, stringsXmlFile)
    }

    private fun escapeXml(raw: String): String =
        raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
