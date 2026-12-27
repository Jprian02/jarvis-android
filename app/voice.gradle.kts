// Fetches the offline voice files once (about 400 MB of downloads, kept in .voice), so they don't have to live in the repository.
import java.net.URI
import java.security.MessageDigest

val cache = rootProject.file(".voice")
val assets = file("src/main/assets")
val libs = file("src/main/jniLibs")

fun fetch(url: String, name: String, sha256: String?): File {
    val out = File(cache, name)
    if (!out.exists()) {
        cache.mkdirs()
        println("Downloading $name")
        val part = File(cache, "$name.part")
        URI(url).toURL().openStream().use { i -> part.outputStream().use { i.copyTo(it) } }
        check(part.renameTo(out)) { "Couldn't save $name" }
    }
    if (sha256 != null) {
        val d = MessageDigest.getInstance("SHA-256")
        out.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; d.update(b, 0, n) } }
        val got = d.digest().joinToString("") { "%02x".format(it) }
        if (got != sha256) { out.delete(); error("$name is damaged or was changed (got $got). Run the build again.") }
    }
    return out
}

val fetchVoice by tasks.registering {
    group = "build setup"
    description = "Downloads the offline voice engines and models."
    doLast {
        if (!File(libs, "arm64-v8a/libsherpa-onnx-jni.so").exists()) {
            val f = fetch("https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-v2.0.4-android.tar.bz2", "sherpa-onnx-android.tar.bz2",
                "f173fd0253aba5a2258816a72dc2789e34f9a7ac27d29994e347adb9bdfe7305")
            copy {
                from(tarTree(resources.bzip2(f)))
                include("**/libonnxruntime.so", "**/libsherpa-onnx-jni.so")
                eachFile { path = path.substringAfter("jniLibs/") }
                includeEmptyDirs = false
                into(libs)
            }
        }
        if (!File(assets, "hd/encoder.onnx").exists()) {
            val f = fetch("https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-zipformer-gigaspeech-2023-12-12.tar.bz2", "zipformer.tar.bz2",
                "0a0e0a5a3d752d1ca951d13bdd71909f4beb6c64aceaa137bcd7981834ef12d9")
            val names = mapOf("encoder-epoch-30-avg-1.int8.onnx" to "encoder.onnx", "decoder-epoch-30-avg-1.onnx" to "decoder.onnx",
                "joiner-epoch-30-avg-1.int8.onnx" to "joiner.onnx", "tokens.txt" to "tokens.txt")
            copy {
                from(tarTree(resources.bzip2(f)))
                include { it.isDirectory || it.name in names.keys }
                eachFile { path = names.getValue(name) }
                includeEmptyDirs = false
                into(File(assets, "hd"))
            }
        }
        if (!File(assets, "model-en-us/am/final.mdl").exists()) {
            val f = fetch("https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip", "vosk.zip", null)
            copy {
                from(zipTree(f))
                eachFile { path = path.substringAfter('/') }
                includeEmptyDirs = false
                into(File(assets, "model-en-us"))
            }
        }
    }
}
