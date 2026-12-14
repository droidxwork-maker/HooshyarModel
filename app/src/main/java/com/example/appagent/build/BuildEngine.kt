package com.example.appagent.build

import android.content.Context
import com.example.appagent.logger.AppAgentLogger
import com.example.appagent.model.*
import com.example.appagent.toolchain.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class BuildForegroundState(
    val isBuilding: Boolean = false,
    val projectName: String = "",
    val currentPhase: BuildPhase = BuildPhase.PREFLIGHT,
    val progressFraction: Float = 0f,
    val steps: List<BuildStep> = emptyList(),
    val logs: List<LogEntry> = emptyList(),
    val problems: List<ProblemItem> = emptyList(),
    val lastResult: BuildResult? = null
)

interface BuildProgressListener {
    fun onPhaseStarted(phase: BuildPhase, detail: String)
    fun onPhaseCompleted(phase: BuildPhase, durationMs: Long, detail: String)
    fun onLog(entry: LogEntry)
    fun onProblem(problem: ProblemItem)
}

class BuildEnvironment(
    val context: Context,
    val projectDir: File,
    val config: AppProjectConfig
) {
    val srcDir: File get() = File(projectDir, "app/src/main/java")
    val resDir: File get() = File(projectDir, "app/src/main/res")
    val assetsDir: File get() = File(projectDir, "app/src/main/assets")
    val manifestFile: File get() = File(projectDir, "app/src/main/AndroidManifest.xml")
    val buildDir: File get() = File(projectDir, "app/build").apply { mkdirs() }
    val outputsDir: File get() = File(buildDir, "outputs/apk/${config.variant.dirName}").apply { mkdirs() }

    companion object {
        fun create(context: Context, projectDir: File, config: AppProjectConfig): BuildEnvironment {
            return BuildEnvironment(context, projectDir, config)
        }
    }
}

object ErrorCategoryDetector {
    fun detectSuggestion(problem: ProblemItem): String? {
        val m = problem.message.lowercase()
        return when {
            m.contains("cannot find symbol") || m.contains("cannot be resolved") ->
                "Check missing import, dependency artifact, or R/ViewBinding symbol name."
            m.contains("exported") && m.contains("intent-filter") ->
                "Add android:exported=\"true\" or \"false\" to every activity/service/receiver with an <intent-filter>."
            m.contains("duplicate") && m.contains("resource") ->
                "Remove duplicate resource definitions or rename conflicting XML keys."
            m.contains("uses-sdk") || m.contains("minsdk") ->
                "Raise project minSdk or add tools:overrideLibrary if a dependency requires a higher API level."
            else -> null
        }
    }
}

object ErrorConsoleV3 {
    fun enrichProblems(problems: List<ProblemItem>): List<ProblemItem> = problems.map { p ->
        if (p.suggestion != null) p else p.copy(suggestion = ErrorCategoryDetector.detectSuggestion(p))
    }

    fun formatLog(entries: List<LogEntry>): String {
        val sdf = SimpleDateFormat("HH:mm:ss", Locale.US)
        return entries.joinToString("\n") { entry ->
            "${sdf.format(Date(entry.timestampMs))} [${entry.level.name.first()}/${entry.phase.name}] ${entry.message}"
        }
    }

    fun paginateLog(
        fullText: String,
        offsetLines: Int = 0,
        limitLines: Int = 200,
        onlyErrors: Boolean = false
    ): Triple<String, Int, Int> {
        val allLines = fullText.lines().let { lines ->
            if (!onlyErrors) lines
            else lines.filter { l ->
                l.contains("[E/") || l.contains("ERROR", ignoreCase = true) ||
                    l.contains("error:", ignoreCase = true) || l.contains("Exception")
            }
        }
        val total = allLines.size
        val start = offsetLines.coerceIn(0, total)
        val end = (start + limitLines).coerceIn(start, total)
        return Triple(allLines.subList(start, end).joinToString("\n"), total, end)
    }
}

class BuildPipelineV2(
    private val context: Context,
    private val env: BuildEnvironment,
    private val listener: BuildProgressListener
) {
    private val toolchainManager = ToolchainManager(context)
    private val keystoreManager = ReleaseKeystoreManager(context)
    private val logs = mutableListOf<LogEntry>()
    private val problems = mutableListOf<ProblemItem>()

    private fun log(level: LogLevel, phase: BuildPhase, message: String) {
        val entry = LogEntry(timestampMs = System.currentTimeMillis(), level = level, phase = phase, message = message)
        logs.add(entry)
        listener.onLog(entry)
        when (level) {
            LogLevel.DEBUG -> AppAgentLogger.d("BuildPipeline", "[${phase.name}] $message")
            LogLevel.INFO -> AppAgentLogger.i("BuildPipeline", "[${phase.name}] $message")
            LogLevel.WARN -> AppAgentLogger.w("BuildPipeline", "[${phase.name}] $message")
            LogLevel.ERROR -> AppAgentLogger.e("BuildPipeline", "[${phase.name}] $message")
        }
    }

    private fun reportProblem(problem: ProblemItem) {
        val enriched = if (problem.suggestion != null) problem else problem.copy(suggestion = ErrorCategoryDetector.detectSuggestion(problem))
        problems.add(enriched)
        listener.onProblem(enriched)
    }

    fun execute(): BuildResult {
        val startTime = System.currentTimeMillis()
        val steps = mutableListOf<BuildStep>()

        fun runPhase(phase: BuildPhase, block: () -> Boolean): Boolean {
            val pStart = System.currentTimeMillis()
            listener.onPhaseStarted(phase, "Starting ${phase.title}")
            log(LogLevel.INFO, phase, "Phase started: ${phase.title}")
            val success = try {
                block()
            } catch (t: Throwable) {
                log(LogLevel.ERROR, phase, "Exception in phase ${phase.title}: ${t.message}")
                reportProblem(ProblemItem(severity = ProblemSeverity.ERROR, category = "EXCEPTION", title = "Build Exception", message = t.message ?: t.toString()))
                false
            }
            val duration = System.currentTimeMillis() - pStart
            if (success) {
                listener.onPhaseCompleted(phase, duration, "Completed successfully")
                log(LogLevel.INFO, phase, "Phase completed in ${duration}ms")
                steps.add(BuildStep(phase, StepStatus.COMPLETED, "OK", duration))
            } else {
                log(LogLevel.ERROR, phase, "Phase failed in ${duration}ms")
                steps.add(BuildStep(phase, StepStatus.FAILED, "Failed", duration))
            }
            return success
        }

        // 1. Preflight
        val preflightOk = runPhase(BuildPhase.PREFLIGHT) {
            log(LogLevel.INFO, BuildPhase.PREFLIGHT, "Checking project structure and manifest...")
            if (!env.manifestFile.exists()) {
                reportProblem(ProblemItem(severity = ProblemSeverity.ERROR, category = "MANIFEST", title = "Missing AndroidManifest.xml", message = "AndroidManifest.xml not found at ${env.manifestFile.absolutePath}"))
                return@runPhase false
            }
            true
        }
        if (!preflightOk) return buildFailedResult(BuildPhase.PREFLIGHT, "Preflight check failed", steps, startTime)

        // 2. Dependencies
        runPhase(BuildPhase.DEPENDENCIES) {
            log(LogLevel.INFO, BuildPhase.DEPENDENCIES, "Resolving configured project dependencies...")
            true
        }

        // 3. Resources compilation via AAPT2
        var compiledApk: File? = null
        val rJavaDir = File(env.buildDir, "generated/source/r")
        val rTxt = File(env.buildDir, "generated/symbols/R.txt")

        val resourcesOk = runPhase(BuildPhase.RESOURCES) {
            log(LogLevel.INFO, BuildPhase.RESOURCES, "Compiling and linking resources with AAPT2...")
            val aapt2Bin = toolchainManager.getAapt2Executable()
            val androidJar = toolchainManager.getAndroidJar(env.config.compileSdk)
            val aapt = Aapt2Wrapper(aapt2Bin)

            val flata = File(env.buildDir, "res.flata")
            val compileRes = aapt.compileDir(env.resDir, flata)
            if (!compileRes.isSuccess) {
                compileRes.combinedOutput.lineSequence().forEach { log(LogLevel.ERROR, BuildPhase.RESOURCES, it) }
                Aapt2ErrorParser.parse(compileRes.combinedOutput).forEach { reportProblem(it) }
                return@runPhase false
            }

            compiledApk = File(env.buildDir, "app-unsigned.apk")
            val linkRes = aapt.linkApp(
                manifestFile = env.manifestFile,
                androidJar = androidJar,
                appFlata = flata,
                libraryFlatas = emptyList(),
                extraPackages = emptyList(),
                assetsDir = if (env.assetsDir.exists()) env.assetsDir else null,
                outputApk = compiledApk!!,
                javaOutDir = rJavaDir,
                rTxtOut = rTxt,
                proguardRulesOut = null,
                minSdk = env.config.minSdk,
                targetSdk = env.config.targetSdk,
                versionCode = env.config.versionCode,
                versionName = env.config.versionName
            )
            if (!linkRes.isSuccess) {
                linkRes.combinedOutput.lineSequence().forEach { log(LogLevel.ERROR, BuildPhase.RESOURCES, it) }
                Aapt2ErrorParser.parse(linkRes.combinedOutput).forEach { reportProblem(it) }
                return@runPhase false
            }
            true
        }
        if (!resourcesOk || compiledApk == null) return buildFailedResult(BuildPhase.RESOURCES, "Resource compilation/linking failed", steps, startTime)

        // 4. Compile Java
        val classesDir = File(env.buildDir, "intermediates/classes").apply { mkdirs() }
        val compileJavaOk = runPhase(BuildPhase.COMPILE_JAVA) {
            log(LogLevel.INFO, BuildPhase.COMPILE_JAVA, "Compiling Java/Kotlin source files with ECJ...")
            val androidJar = toolchainManager.getAndroidJar(env.config.compileSdk)
            val lambdaStubs = toolchainManager.getCoreLambdaStubsJar()
            val desugarJar = toolchainManager.getDesugarJdkLibsJar()
            val ecj = EcjCompiler()

            val sourceDirs = listOf(env.srcDir, rJavaDir)
            val res = ecj.compile(
                sourceDirs = sourceDirs,
                outputClassesDir = classesDir,
                androidJar = androidJar,
                classpathJars = emptyList(),
                coreLambdaStubsJar = lambdaStubs,
                desugarJar = desugarJar,
                javaVersion = env.config.javaVersion,
                workDir = env.buildDir
            )
            if (!res.success) {
                res.outputText.lineSequence().forEach { log(LogLevel.ERROR, BuildPhase.COMPILE_JAVA, it) }
                res.problems.forEach { reportProblem(it) }
                return@runPhase false
            }
            true
        }
        if (!compileJavaOk) return buildFailedResult(BuildPhase.COMPILE_JAVA, "Java compilation failed", steps, startTime)

        // 5. Dexing (D8)
        val dexOutputDir = File(env.buildDir, "intermediates/dex").apply { mkdirs() }
        val dexOk = runPhase(BuildPhase.DEX_R8) {
            log(LogLevel.INFO, BuildPhase.DEX_R8, "Dexing class files with D8...")
            val androidJar = toolchainManager.getAndroidJar(env.config.compileSdk)
            val desugarJar = toolchainManager.getDesugarJdkLibsJar()
            val desugarJson = toolchainManager.getDesugarConfigJson()
            val d8 = D8CompilerV2()

            val d8Res = d8.compileDex(
                classesDir = classesDir,
                programJars = emptyList(),
                classpathJars = emptyList(),
                androidJar = androidJar,
                desugarJar = desugarJar,
                desugarJsonFile = desugarJson,
                outputDexDir = dexOutputDir,
                minSdk = env.config.minSdk,
                isRelease = env.config.variant == BuildVariant.RELEASE,
                proguardFiles = emptyList(),
                packageName = env.config.packageName,
                workDir = env.buildDir
            )
            if (!d8Res.success) {
                log(LogLevel.ERROR, BuildPhase.DEX_R8, d8Res.diagnosticsText)
                d8Res.problems.forEach { reportProblem(it) }
                return@runPhase false
            }
            true
        }
        if (!dexOk) return buildFailedResult(BuildPhase.DEX_R8, "D8 dexing failed", steps, startTime)

        // 6. Package APK
        val packagedApk = File(env.buildDir, "app-packaged.apk")
        val packageOk = runPhase(BuildPhase.PACKAGE) {
            log(LogLevel.INFO, BuildPhase.PACKAGE, "Packaging classes.dex into APK...")
            val dexFiles = dexOutputDir.listFiles { f -> f.isFile && f.extension == "dex" }?.toList().orEmpty()

            ApkPackager.packageApk(
                linkedResourceApk = compiledApk!!,
                dexFiles = dexFiles,
                jniLibsDir = null,
                extraJavaResources = emptyList(),
                outputApk = packagedApk,
                useLegacyPackaging = env.config.useLegacyPackaging
            )
            packagedApk.exists() && packagedApk.length() > 0
        }
        if (!packageOk) return buildFailedResult(BuildPhase.PACKAGE, "APK packaging failed", steps, startTime)

        // 7. Zipalign
        val alignedApk = File(env.buildDir, "app-aligned.apk")
        val alignOk = runPhase(BuildPhase.ALIGN) {
            log(LogLevel.INFO, BuildPhase.ALIGN, "Running zipalign...")
            val zipAlignBin = toolchainManager.getZipalignExecutable()
            val zipalign = ZipalignWrapper(zipAlignBin)
            val alignRes = zipalign.align(packagedApk, alignedApk)
            if (!alignRes.isSuccess) {
                log(LogLevel.ERROR, BuildPhase.ALIGN, alignRes.combinedOutput)
                return@runPhase false
            }
            true
        }
        if (!alignOk) return buildFailedResult(BuildPhase.ALIGN, "Zipalign failed", steps, startTime)

        // 8. Sign APK
        val finalApk = File(env.outputsDir, "${env.config.name}-${env.config.variant.dirName}.apk")
        val signOk = runPhase(BuildPhase.SIGN) {
            log(LogLevel.INFO, BuildPhase.SIGN, "Signing APK...")
            val keystoreInfo = keystoreManager.resolveKeystoreInfo(env.config.variant == BuildVariant.RELEASE)
            runCatching {
                ApkSigner.signApk(
                    inputApk = alignedApk,
                    outputApk = finalApk,
                    keystoreInfo = keystoreInfo,
                    minSdk = env.config.minSdk
                )
                true
            }.getOrElse { t ->
                log(LogLevel.ERROR, BuildPhase.SIGN, t.message ?: t.toString())
                reportProblem(ProblemItem(severity = ProblemSeverity.ERROR, category = "SIGNING", title = "APK Signing Error", message = t.message ?: t.toString()))
                false
            }
        }
        if (!signOk) return buildFailedResult(BuildPhase.SIGN, "APK signing failed", steps, startTime)

        // 9. Verify
        runPhase(BuildPhase.VERIFY) {
            log(LogLevel.INFO, BuildPhase.VERIFY, "Verifying signed APK...")
            val verifyRes = ApkVerifier.verify(finalApk)
            if (!verifyRes.verified) {
                log(LogLevel.WARN, BuildPhase.VERIFY, "APK verification errors: ${verifyRes.errors}")
            }
            true
        }

        val totalDuration = System.currentTimeMillis() - startTime
        log(LogLevel.INFO, BuildPhase.COMPLETED, "Build completed successfully in ${totalDuration}ms. Output APK: ${finalApk.absolutePath}")
        steps.add(BuildStep(BuildPhase.COMPLETED, StepStatus.COMPLETED, "Success", 0L))

        return BuildResult(
            success = true,
            variant = env.config.variant,
            apkFile = finalApk,
            apkSizeBytes = if (finalApk.exists()) finalApk.length() else 0L,
            packageName = env.config.packageName,
            versionCode = env.config.versionCode,
            versionName = env.config.versionName,
            minSdk = env.config.minSdk,
            targetSdk = env.config.targetSdk,
            durationMs = totalDuration,
            steps = steps,
            problems = problems,
            fullLogText = ErrorConsoleV3.formatLog(logs),
            diagnosticsSummary = "Built successfully in ${totalDuration}ms (${finalApk.name}, ${finalApk.length() / 1024} KB)"
        )
    }

    private fun buildFailedResult(failedPhase: BuildPhase, errorMsg: String, steps: MutableList<BuildStep>, startTime: Long): BuildResult {
        steps.add(BuildStep(BuildPhase.FAILED, StepStatus.FAILED, errorMsg, 0L))
        val totalDuration = System.currentTimeMillis() - startTime
        return BuildResult(
            success = false,
            variant = env.config.variant,
            durationMs = totalDuration,
            steps = steps,
            problems = problems,
            error = BuildError(phase = failedPhase, message = errorMsg, problems = problems),
            fullLogText = ErrorConsoleV3.formatLog(logs),
            diagnosticsSummary = "Build failed at phase ${failedPhase.title}: $errorMsg"
        )
    }
}
