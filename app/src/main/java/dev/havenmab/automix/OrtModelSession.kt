package dev.havenmab.automix

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtProvider
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import java.io.File
import java.io.IOException
import java.util.EnumSet

/** 尝试用 NNAPI 执行模型，保留 ORT 的 CPU 分区与运行失败后的 CPU 重试。 */
internal class OrtModelSession(
    private val environment: OrtEnvironment,
    private val weights: ByteArray,
    private val threads: Int,
    nnapiCacheDir: File? = null
) : AutoCloseable {
    private var probePending = false
    private var usesNnapiSession = false
    private var session = tryNnapi(nnapiCacheDir) ?: create()

    var ep: String = "cpu"
        private set

    fun run(inputs: Map<String, OnnxTensor>): OrtSession.Result {
        val result = try {
            session.run(inputs)
        } catch (failure: OrtException) {
            if (!usesNnapiSession) throw failure
            if (probePending) finishProbe()
            val cpu = create()
            session.close()
            session = cpu
            usesNnapiSession = false
            ep = "cpu"
            session.run(inputs)
        }
        if (probePending && finishProbe()) ep = "nnapi"
        return result
    }

    private fun create(profilePath: String? = null): OrtSession = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(threads)
        options.setInterOpNumThreads(1)
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        options.setMemoryPatternOptimization(true)
        options.setCPUArenaAllocator(true)
        if (profilePath != null) {
            options.addNnapi(EnumSet.of(NNAPIFlags.CPU_DISABLED))
            options.enableProfiling(profilePath)
        }
        environment.createSession(weights, options)
    }

    private fun tryNnapi(cacheDir: File?): OrtSession? {
        if (cacheDir == null || OrtProvider.NNAPI !in OrtEnvironment.getAvailableProviders()) return null
        return try {
            create(File(cacheDir, "automix-ort-${System.nanoTime()}").path).also {
                usesNnapiSession = true
                probePending = true
            }
        } catch (_: OrtException) {
            null
        } catch (_: LinkageError) {
            null
        }
    }

    private fun finishProbe(): Boolean {
        probePending = false
        return try {
            val path = session.endProfiling()
            if (path.isEmpty()) return false
            val trace = File(path)
            try {
                // ORT 注册了 NNAPI 时也可能全图走 CPU。只在执行记录出现 NNAPI 节点时报告它。
                trace.useLines { lines -> lines.any { NNAPI_NODE.containsMatchIn(it) } }
            } finally {
                trace.delete()
            }
        } catch (_: OrtException) {
            false
        } catch (_: IOException) {
            false
        }
    }

    override fun close() {
        if (probePending) finishProbe()
        session.close()
    }

    private companion object {
        val NNAPI_NODE = Regex("\"provider\"\\s*:\\s*\"NnapiExecutionProvider\"", RegexOption.IGNORE_CASE)
    }
}
