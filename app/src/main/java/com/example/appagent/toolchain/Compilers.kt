package com.example.appagent.toolchain

import com.android.tools.r8.CompilationFailedException
import com.android.tools.r8.D8
import com.android.tools.r8.D8Command
import com.android.tools.r8.Diagnostic
import com.android.tools.r8.DiagnosticsHandler
import com.android.tools.r8.OutputMode
import com.android.tools.r8.R8
import com.android.tools.r8.R8Command
import com.example.appagent.logger.AppAgentLogger
import com.example.appagent.model.JavaVersion
import com.example.appagent.model.ProblemItem
import com.example.appagent.model.ProblemSeverity
import org.eclipse.jdt.core.compiler.batch.BatchCompiler
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object Aapt2ErrorParser {
    private val ERROR_LINE_REGEX = Regex("""^(.+?):(\d+):\s*(?:(\d+):\s*)?(error|warning):\s*(.+)$""", RegexOption.IGNORE_CASE)

    fun parse(output: String): List<ProblemItem> {
        val list = mutableListOf<ProblemItem>()
        output.lineSequence().forEach { line ->
            val trimmed = line.trim()
            val match = ERROR_LINE_REGEX.matchEntire(trimmed)
            if (match != null) {
                val file = match.groupValues[1]
                val ln = match.groupValues[2].toIntOrNull()
                val col = match.groupValues[3].toIntOrNull()
                val sev = if (match.groupValues[4].equals("warning", true)) ProblemSeverity.WARNING else ProblemSeverity.ERROR
                val msg = match.groupValues[5]
                list.add(
                    ProblemItem(
                        severity = sev,
                        category = "AAPT2",
                        title = if (sev == ProblemSeverity.ERROR) "Resource Error" else "Resource Warning",
                        message = msg,
                        filePath = file,
                        line = ln,
                        column = col
                    )
                )
            } else if (trimmed.contains("error:", ignoreCase = true)) {
                list.add(
                    ProblemItem(
                        severity = ProblemSeverity.ERROR,
                        category = "AAPT2",
                        title = "Resource Error",
                        message = trimmed
                    )
                )
            }
        }
        return list
    }
}

class Aapt2Wrapper(private val aapt2Bin: File) {
    fun compileDir(resDir: File, outputFlata: File): ProcessResult {
        outputFlata.parentFile?.mkdirs()
        if (outputFlata.exists()) outputFlata.delete()
        val cmd = listOf(
            aapt2Bin.absolutePath,
            "compile",
            "--dir", resDir.absolutePath,
            "-o", outputFlata.absolutePath
        )
        return ProcessRunner.run(cmd)
    }

    fun linkApp(
        manifestFile: File,
        androidJar: File,
        appFlata: File,
        libraryFlatas: List<File>,
        extraPackages: List<String>,
        assetsDir: File?,
        outputApk: File,
        javaOutDir: File,
        rTxtOut: File,
        proguardRulesOut: File?,
        minSdk: Int,
        targetSdk: Int,
        versionCode: Int,
        versionName: String
    ): ProcessResult {
        outputApk.parentFile?.mkdirs()
        javaOutDir.mkdirs()
        rTxtOut.parentFile?.mkdirs()

        val cmd = mutableListOf(
            aapt2Bin.absolutePath,
            "link",
            "-o", outputApk.absolutePath,
            "-I", androidJar.absolutePath,
            "--manifest", manifestFile.absolutePath,
            "--java", javaOutDir.absolutePath,
            "--output-text-symbols", rTxtOut.absolutePath,
            "--min-sdk-version", minSdk.toString(),
            "--target-sdk-version", targetSdk.toString(),
            "--version-code", versionCode.toString(),
            "--version-name", versionName,
            "--no-version-vectors",
            "--no-version-transitions",
            "--no-resource-deduping",
            "--no-resource-removal",
            "--auto-add-overlay"
        )
        if (proguardRulesOut != null) {
            proguardRulesOut.parentFile?.mkdirs()
            cmd.add("--proguard")
            cmd.add(proguardRulesOut.absolutePath)
        }
        if (assetsDir != null && assetsDir.exists() && assetsDir.listFiles()?.isNotEmpty() == true) {
            cmd.add("-A")
            cmd.add(assetsDir.absolutePath)
        }
        extraPackages.distinct().filter { it.isNotBlank() }.forEach { pkg ->
            cmd.add("--extra-packages")
            cmd.add(pkg)
        }
        libraryFlatas.filter { it.exists() && it.length() > 0 }.forEach { flata ->
            cmd.add(flata.absolutePath)
        }
        if (appFlata.exists() && appFlata.length() > 0) {
            cmd.add(appFlata.absolutePath)
        }
        return ProcessRunner.run(cmd)
    }
}

data class EcjCompileResult(
    val success: Boolean,
    val outputText: String,
    val problems: List<ProblemItem>,
    val compiledClassCount: Int
)

class EcjCompiler {
    private val errorHeaderRegex = Regex("""^\s*\d+\.\s+ERROR\b""", RegexOption.MULTILINE)
    private val summaryErrorRegex = Regex("""\(\s*(\d+)\s+error""", RegexOption.IGNORE_CASE)

    fun compile(
        sourceDirs: List<File>,
        outputClassesDir: File,
        androidJar: File,
        classpathJars: List<File>,
        coreLambdaStubsJar: File,
        desugarJar: File,
        javaVersion: JavaVersion,
        workDir: File
    ): EcjCompileResult {
        outputClassesDir.deleteRecursively()
        outputClassesDir.mkdirs()

        val javaFiles = mutableListOf<File>()
        sourceDirs.forEach { dir ->
            if (dir.exists()) {
                dir.walkTopDown()
                    .filter { it.isFile && it.extension.equals("java", true) }
                    .forEach { javaFiles.add(it) }
            }
        }
        if (javaFiles.isEmpty()) {
            return EcjCompileResult(false, "No .java source files found.", emptyList(), 0)
        }

        val cpJars = buildList {
            add(androidJar)
            add(coreLambdaStubsJar)
            add(desugarJar)
            addAll(classpathJars.filter { it.exists() && it.length() > 0 })
        }.distinctBy { it.absolutePath }

        // For Java 11+, generate StringConcatFactory stub with -source 8 -target 8 if not already compiled
        val concatStubDir = File(workDir, "string_concat_stub").apply { mkdirs() }
        if (javaVersion.major >= 11) {
            ensureStringConcatFactoryStub(concatStubDir, androidJar)
        }

        val effectiveCp = buildList {
            if (javaVersion.major >= 11 && concatStubDir.exists()) add(concatStubDir.absolutePath)
            cpJars.forEach { add(it.absolutePath) }
        }.joinToString(File.pathSeparator)

        val argFile = File(workDir, "ecj_sources.txt")
        argFile.writeText(javaFiles.joinToString("\n") { "\"${it.absolutePath}\"" }, Charsets.UTF_8)

        val args = mutableListOf(
            "-encoding", "UTF-8",
            "-source", javaVersion.versionString,
            "-target", javaVersion.versionString,
            "-cp", effectiveCp,
            "-d", outputClassesDir.absolutePath,
            "-nowarn"
        )
        if (javaVersion.major >= 11) {
            args.add("-proceedOnError")
        }
        args.add("@${argFile.absolutePath}")

        val outSw = StringWriter()
        val errSw = StringWriter()
        val ok = BatchCompiler.compile(
            args.toTypedArray(),
            PrintWriter(outSw),
            PrintWriter(errSw),
            null
        )

        val combined = buildString {
            val o = outSw.toString()
            val e = errSw.toString()
            if (o.isNotBlank()) appendLine(o)
            if (e.isNotBlank()) appendLine(e)
        }

        val hasRealErrors = errorHeaderRegex.containsMatchIn(combined) ||
            (summaryErrorRegex.find(combined)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0) > 0

        val classCount = outputClassesDir.walkTopDown().count { it.isFile && it.extension == "class" }
        val finalSuccess = ok && !hasRealErrors && classCount > 0
        val problems = parseEcjProblems(combined)

        return EcjCompileResult(
            success = finalSuccess,
            outputText = combined,
            problems = problems,
            compiledClassCount = classCount
        )
    }

    private fun ensureStringConcatFactoryStub(stubClassesDir: File, androidJar: File) {
        val marker = File(stubClassesDir, "java/lang/invoke/StringConcatFactory.class")
        if (marker.exists()) return
        val srcFile = File(stubClassesDir, "src/java/lang/invoke/StringConcatFactory.java")
        srcFile.parentFile?.mkdirs()
        srcFile.writeText(
            """
            package java.lang.invoke;
            public final class StringConcatFactory {
                public static CallSite makeConcat(MethodHandles.Lookup lookup, String name, MethodType concatType) throws StringConcatException {
                    return null;
                }
                public static CallSite makeConcatWithConstants(MethodHandles.Lookup lookup, String name, MethodType concatType, String recipe, Object... constants) throws StringConcatException {
                    return null;
                }
            }
            """.trimIndent(),
            Charsets.UTF_8
        )
        val out = StringWriter()
        val err = StringWriter()
        BatchCompiler.compile(
            arrayOf(
                "-source", "8",
                "-target", "8",
                "-cp", androidJar.absolutePath,
                "-d", stubClassesDir.absolutePath,
                "-nowarn",
                srcFile.absolutePath
            ),
            PrintWriter(out),
            PrintWriter(err),
            null
        )
    }

    private fun parseEcjProblems(output: String): List<ProblemItem> {
        val problems = mutableListOf<ProblemItem>()
        val lines = output.lines()
        val locRegex = Regex("""^\s*\d+\.\s+(ERROR|WARNING)\s+in\s+(.+?)\s+\(at line\s+(\d+)\)""")
        var i = 0
        while (i < lines.size) {
            val m = locRegex.find(lines[i])
            if (m != null) {
                val sev = if (m.groupValues[1] == "WARNING") ProblemSeverity.WARNING else ProblemSeverity.ERROR
                val file = m.groupValues[2]
                val lineNum = m.groupValues[3].toIntOrNull()
                val detail = buildString {
                    var j = i + 1
                    while (j < lines.size && !locRegex.containsMatchIn(lines[j]) && !lines[j].startsWith("---")) {
                        if (lines[j].isNotBlank()) appendLine(lines[j].trim())
                        j++
                    }
                }.trim()
                problems.add(
                    ProblemItem(
                        severity = sev,
                        category = "JAVA",
                        title = if (sev == ProblemSeverity.ERROR) "Java Compilation Error" else "Java Warning",
                        message = detail.ifBlank { lines[i] },
                        filePath = file,
                        line = lineNum
                    )
                )
            }
            i++
        }
        return problems
    }
}

object DesugarConfig {
    fun prepare(desugarJsonFile: File): String? {
        if (!desugarJsonFile.exists() || desugarJsonFile.length() == 0L) return null
        return runCatching { desugarJsonFile.readText(Charsets.UTF_8) }.getOrNull()
    }

    fun applyToBuilder(builder: Any, desugarJsonFile: File) {
        if (!desugarJsonFile.exists() || desugarJsonFile.length() == 0L) return
        runCatching {
            val strResClass = Class.forName("com.android.tools.r8.StringResource")
            val fromFileMethod = strResClass.getMethod("fromFile", Path::class.java)
            val stringResource = fromFileMethod.invoke(null, desugarJsonFile.toPath())

            val addMethod = builder.javaClass.methods.firstOrNull {
                (it.name == "addDesugaredLibraryConfiguration" || it.name == "setDesugaredLibraryConfiguration") &&
                    it.parameterCount == 1
            }
            if (addMethod != null) {
                val paramType = addMethod.parameterTypes[0]
                when {
                    paramType.isAssignableFrom(strResClass) -> addMethod.invoke(builder, stringResource)
                    paramType == String::class.java -> addMethod.invoke(builder, desugarJsonFile.readText(Charsets.UTF_8))
                }
            }
        }.onFailure {
            AppAgentLogger.w("DesugarConfig", "Could not attach desugar JSON via reflection: ${it.message}")
        }
    }
}

object DuplicateClassDetector {
    /**
     * Filters duplicate .class entries across multiple dependency JARs so D8/R8 never fails on
     * "Type X is defined multiple times", writing unique filtered-<sha256_12>-<name>.jar archives.
     */
    fun filterJars(inputJars: List<File>, outputDir: File): List<File> {
        outputDir.deleteRecursively()
        outputDir.mkdirs()
        val seenClasses = HashSet<String>()
        val resultJars = mutableListOf<File>()

        inputJars.filter { it.exists() && it.length() > 0 }.forEach { jar ->
            val shaPrefix = sha256Short(jar)
            val filteredJar = File(outputDir, "filtered-$shaPrefix-${jar.name}")
            var keptEntries = 0
            ZipInputStream(FileInputStream(jar)).use { zis ->
                ZipOutputStream(FileOutputStream(filteredJar)).use { zos ->
                    var entry = zis.nextEntry
                    val buf = ByteArray(16 * 1024)
                    val localSeen = HashSet<String>()
                    while (entry != null) {
                        val name = entry.name
                        if (!entry.isDirectory && localSeen.add(name)) {
                            val shouldInclude = when {
                                name.endsWith(".class") -> {
                                    if (name == "module-info.class" || name.endsWith("/module-info.class")) false
                                    else seenClasses.add(name)
                                }
                                name.startsWith("META-INF/") && (
                                    name.endsWith(".SF") || name.endsWith(".DSA") ||
                                        name.endsWith(".RSA") || name.equals("META-INF/MANIFEST.MF", true)
                                    ) -> false
                                else -> true
                            }
                            if (shouldInclude) {
                                zos.putNextEntry(ZipEntry(name))
                                var read: Int
                                while (zis.read(buf).also { read = it } != -1) {
                                    zos.write(buf, 0, read)
                                }
                                zos.closeEntry()
                                keptEntries++
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
            if (keptEntries > 0) {
                resultJars.add(filteredJar)
            } else {
                filteredJar.delete()
            }
        }
        return resultJars
    }

    private fun sha256Short(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(file.absolutePath.toByteArray())
        md.update(file.length().toString().toByteArray())
        return md.digest().joinToString("") { "%02x".format(it) }.take(12)
    }
}

object ProguardRuleSanitizer {
    private val UNSUPPORTED_PREFIXES = listOf("-libraryjars", "-injars", "-outjars", "-basedirectory")

    fun sanitize(rawRules: String): String {
        return rawRules.lineSequence()
            .filter { line ->
                val t = line.trim()
                UNSUPPORTED_PREFIXES.none { t.startsWith(it, ignoreCase = true) }
            }
            .joinToString("\n")
    }
}

object DynamicRuleGenerator {
    fun generateBaselineRules(packageName: String): List<String> = listOf(
        "-dontobfuscate",
        "-dontwarn **",
        "-ignorewarnings",
        "-keep class $packageName.** { *; }",
        "-keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }",
        "-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod"
    )
}

data class DexResult(
    val success: Boolean,
    val dexFiles: List<File>,
    val diagnosticsText: String,
    val problems: List<ProblemItem>
)

class D8CompilerV2 {
    fun compileDex(
        classesDir: File,
        programJars: List<File>,
        classpathJars: List<File>,
        androidJar: File,
        desugarJar: File,
        desugarJsonFile: File,
        outputDexDir: File,
        minSdk: Int,
        isRelease: Boolean,
        proguardFiles: List<File>,
        packageName: String,
        workDir: File
    ): DexResult {
        outputDexDir.deleteRecursively()
        outputDexDir.mkdirs()

        val dedupDir = File(workDir, "dedup_jars")
        val allProgramJars = buildList {
            addAll(programJars)
            if (desugarJar.exists() && desugarJar.length() > 0) add(desugarJar)
        }
        val filteredProgramJars = DuplicateClassDetector.filterJars(allProgramJars, dedupDir)
        val classFiles = classesDir.walkTopDown().filter { it.isFile && it.extension == "class" }.toList()

        val diagMessages = mutableListOf<String>()
        val diagProblems = mutableListOf<ProblemItem>()
        val handler = object : DiagnosticsHandler {
            override fun error(error: Diagnostic) {
                val msg = error.diagnosticMessage
                diagMessages.add("ERROR: $msg")
                diagProblems.add(ProblemItem(ProblemSeverity.ERROR, "D8/R8", "Dex/R8 Error", msg))
            }

            override fun warning(warning: Diagnostic) {
                diagMessages.add("WARN: ${warning.diagnosticMessage}")
            }

            override fun info(info: Diagnostic) {
                diagMessages.add("INFO: ${info.diagnosticMessage}")
            }
        }

        return try {
            if (isRelease) {
                runR8WithFallback(
                    classFiles = classFiles,
                    programJars = filteredProgramJars,
                    classpathJars = classpathJars,
                    androidJar = androidJar,
                    desugarJsonFile = desugarJsonFile,
                    outputDexDir = outputDexDir,
                    minSdk = minSdk,
                    proguardFiles = proguardFiles,
                    packageName = packageName,
                    handler = handler,
                    workDir = workDir
                )
            } else {
                runD8(
                    classFiles = classFiles,
                    programJars = filteredProgramJars,
                    classpathJars = classpathJars,
                    androidJar = androidJar,
                    desugarJsonFile = desugarJsonFile,
                    outputDexDir = outputDexDir,
                    minSdk = minSdk,
                    handler = handler
                )
            }
            val dexFiles = outputDexDir.listFiles { f -> f.isFile && f.extension == "dex" }
                ?.sortedBy { it.name }
                .orEmpty()
            DexResult(
                success = dexFiles.isNotEmpty() && diagProblems.none { it.severity == ProblemSeverity.ERROR },
                dexFiles = dexFiles,
                diagnosticsText = diagMessages.joinToString("\n"),
                problems = diagProblems
            )
        } catch (e: CompilationFailedException) {
            diagMessages.add("Compilation failed: ${e.message}")
            diagProblems.add(
                ProblemItem(ProblemSeverity.ERROR, "D8/R8", "Dex Compilation Failed", e.message ?: "Unknown R8/D8 error")
            )
            DexResult(false, emptyList(), diagMessages.joinToString("\n"), diagProblems)
        } catch (t: Throwable) {
            diagMessages.add("Dex failure: ${t.message}")
            diagProblems.add(
                ProblemItem(ProblemSeverity.ERROR, "D8/R8", "Dex Exception", t.message ?: t.javaClass.simpleName)
            )
            DexResult(false, emptyList(), diagMessages.joinToString("\n"), diagProblems)
        }
    }

    private fun runD8(
        classFiles: List<File>,
        programJars: List<File>,
        classpathJars: List<File>,
        androidJar: File,
        desugarJsonFile: File,
        outputDexDir: File,
        minSdk: Int,
        handler: DiagnosticsHandler
    ) {
        val builder = D8Command.builder(handler)
            .setMinApiLevel(minSdk)
            .setOutput(outputDexDir.toPath(), OutputMode.DexIndexed)
            .addLibraryFiles(androidJar.toPath())

        classpathJars.filter { it.exists() }.forEach { builder.addLibraryFiles(it.toPath()) }
        classFiles.forEach { builder.addProgramFiles(it.toPath()) }
        programJars.forEach { builder.addProgramFiles(it.toPath()) }
        DesugarConfig.applyToBuilder(builder, desugarJsonFile)

        D8.run(builder.build())
    }

    private fun runR8WithFallback(
        classFiles: List<File>,
        programJars: List<File>,
        classpathJars: List<File>,
        androidJar: File,
        desugarJsonFile: File,
        outputDexDir: File,
        minSdk: Int,
        proguardFiles: List<File>,
        packageName: String,
        handler: DiagnosticsHandler,
        workDir: File
    ) {
        val baselineFile = File(workDir, "baseline_rules.pro")
        baselineFile.writeText(DynamicRuleGenerator.generateBaselineRules(packageName).joinToString("\n"), Charsets.UTF_8)

        val sanitizedCustom = File(workDir, "sanitized_rules.pro")
        val combinedCustom = proguardFiles.filter { it.exists() }
            .joinToString("\n") { ProguardRuleSanitizer.sanitize(it.readText(Charsets.UTF_8)) }
        sanitizedCustom.writeText(combinedCustom, Charsets.UTF_8)

        try {
            executeR8(
                classFiles, programJars, classpathJars, androidJar, desugarJsonFile,
                outputDexDir, minSdk, listOf(baselineFile, sanitizedCustom), handler
            )
        } catch (e: CompilationFailedException) {
            AppAgentLogger.w("D8CompilerV2", "R8 failed with user/AAR rules (${e.message}); retrying with baseline rules only")
            outputDexDir.deleteRecursively()
            outputDexDir.mkdirs()
            executeR8(
                classFiles, programJars, classpathJars, androidJar, desugarJsonFile,
                outputDexDir, minSdk, listOf(baselineFile), handler
            )
        }
    }

    private fun executeR8(
        classFiles: List<File>,
        programJars: List<File>,
        classpathJars: List<File>,
        androidJar: File,
        desugarJsonFile: File,
        outputDexDir: File,
        minSdk: Int,
        ruleFiles: List<File>,
        handler: DiagnosticsHandler
    ) {
        val builder = R8Command.builder(handler)
            .setMinApiLevel(minSdk)
            .setOutput(outputDexDir.toPath(), OutputMode.DexIndexed)
            .addLibraryFiles(androidJar.toPath())

        classpathJars.filter { it.exists() }.forEach { builder.addLibraryFiles(it.toPath()) }
        classFiles.forEach { builder.addProgramFiles(it.toPath()) }
        programJars.forEach { builder.addProgramFiles(it.toPath()) }
        val validRules = ruleFiles.filter { it.exists() && it.length() > 0 }.map { it.toPath() }
        if (validRules.isNotEmpty()) builder.addProguardConfigurationFiles(validRules)
        DesugarConfig.applyToBuilder(builder, desugarJsonFile)

        R8.run(builder.build())
    }
}
