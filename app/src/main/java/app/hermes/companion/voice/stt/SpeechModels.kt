package app.hermes.companion.voice.stt

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File

/** One file of a model, pinned by Hugging Face revision, size and SHA-256. */
internal data class ModelFile(val name: String, val bytes: Long, val sha256: String)

/**
 * An on-device recogniser the lab can download and run. Each model says how to build its own
 * sherpa-onnx config, so adding one (a multilingual model later) is one more entry here.
 */
internal data class SpeechModelSpec(
    val id: String,
    val label: String,
    val licence: String,
    val repository: String,
    val revision: String,
    val files: List<ModelFile>,
    val config: (dir: File, threads: Int) -> OfflineRecognizerConfig,
    val host: String = "https://huggingface.co",
) {
    val totalBytes get() = files.sumOf { it.bytes }
    fun url(file: ModelFile) = "$host/$repository/resolve/$revision/${file.name}"
}

internal object SpeechModels {
    /** NVIDIA Parakeet TDT 0.6B v2, int8 export for sherpa-onnx. The default (user decision). */
    val parakeet = SpeechModelSpec(
        id = "parakeet-tdt-0.6b-v2-int8",
        label = "Parakeet TDT 0.6B v2",
        licence = "NVIDIA Parakeet TDT 0.6B v2, CC-BY-4.0",
        repository = "csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8",
        revision = "84b478d541cdbf0c296a7ab5f1e20a6f8f998114",
        files = listOf(
            ModelFile("encoder.int8.onnx", 652_282_309, "92a10bd9c23936ea0566c29f963bc57c2a5df4261b6a8921c39abea66557ca8b"),
            ModelFile("decoder.int8.onnx", 7_257_753, "4d097bae3bac5c96018d5293ba39f1b657296102b142affda40378f38b020f41"),
            ModelFile("joiner.int8.onnx", 1_739_080, "77a29f3e5ac7d37074e0af465391b80f314015d5b97f0f90c6c7767f1d56f428"),
            ModelFile("tokens.txt", 9_384, "ec182b70dd42113aff6c5372c75cac58c952443eb22322f57bbd7f53977d497d"),
        ),
        config = { dir, threads ->
            OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = File(dir, "encoder.int8.onnx").path,
                        decoder = File(dir, "decoder.int8.onnx").path,
                        joiner = File(dir, "joiner.int8.onnx").path,
                    ),
                    tokens = File(dir, "tokens.txt").path,
                    modelType = "nemo_transducer",
                    numThreads = threads,
                    provider = "cpu",
                ),
                decodingMethod = "greedy_search",
            )
        },
    )

    /** Moonshine base, the smaller fallback in the research doc. */
    val moonshine = SpeechModelSpec(
        id = "moonshine-base-en-int8",
        label = "Moonshine base",
        licence = "Useful Sensors Moonshine base, MIT",
        repository = "csukuangfj/sherpa-onnx-moonshine-base-en-int8",
        revision = "052b0798ad1bf046a140fdd4efcd9426530fa3f5",
        files = listOf(
            ModelFile("preprocess.onnx", 14_077_290, "ffa630d395c5ccf76f5d4954be5b882df76aaf6491519ec01fd82ea7a3819fb2"),
            ModelFile("encode.int8.onnx", 50_311_494, "7e38770f776f2e5583a53b052936005df2ba5c833d7e09c2a5fd796b94bf73e2"),
            ModelFile("uncached_decode.int8.onnx", 122_120_451, "c01f4b35093bcac20d352d23a75a539e772964579f9d024a90e5e6f09cae9987"),
            ModelFile("cached_decode.int8.onnx", 99_983_837, "2db74e51cedf64a8b1be3c8192e0bb5e4923af0e90bd9e87f8e8771873f8ea03"),
            ModelFile("tokens.txt", 436_688, "1165c2aeb9f72f457a83be2d459a09054f27490acd9b41bd43794dfd25e296ea"),
        ),
        config = { dir, threads ->
            OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    moonshine = OfflineMoonshineModelConfig(
                        preprocessor = File(dir, "preprocess.onnx").path,
                        encoder = File(dir, "encode.int8.onnx").path,
                        uncachedDecoder = File(dir, "uncached_decode.int8.onnx").path,
                        cachedDecoder = File(dir, "cached_decode.int8.onnx").path,
                    ),
                    tokens = File(dir, "tokens.txt").path,
                    numThreads = threads,
                    provider = "cpu",
                ),
                decodingMethod = "greedy_search",
            )
        },
    )

    val all = listOf(parakeet, moonshine)
    fun byId(id: String) = all.firstOrNull { it.id == id }
}
