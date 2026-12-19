package com.hadafmand.app.core.localai.model

/** Only static, reviewed HTTPS providers; changing a provider never changes artifact identity. */
enum class ModelDownloadSourceId(val labelFa: String) {
    HUGGING_FACE("Hugging Face — منبع اصلی"),
    HF_MIRROR("HF-Mirror — اختیاری؛ ممکن است به منبع اصلی برگردد")
}

data class ModelDownloadSource(val id: ModelDownloadSourceId, val url: String)

object ModelDownloadSources {
    val huggingFaceHosts = setOf(
        "huggingface.co", "us.aws.cdn.hf.co", "cdn-lfs.hf.co", "cdn-lfs-us-1.hf.co",
        "cdn-lfs-eu-1.hf.co", "cas-bridge.xethub.hf.co", "transfer.xethub.hf.co"
    )

    fun forSpec(spec: ModelSpec, preferred: ModelDownloadSourceId, mirrorEnabled: Boolean): List<ModelDownloadSource> {
        val primary = spec.downloadUrl ?: return emptyList()
        val original = ModelDownloadSource(ModelDownloadSourceId.HUGGING_FACE, primary)
        // Never rewrite arbitrary URLs or accept model-produced addresses as mirrors.
        if (!mirrorEnabled || !primary.startsWith("https://huggingface.co/") || !spec.canDirectDownload) {
            return listOf(original)
        }
        val mirror = ModelDownloadSource(ModelDownloadSourceId.HF_MIRROR,
            "https://hf-mirror.com/" + primary.removePrefix("https://huggingface.co/"))
        return if (preferred == ModelDownloadSourceId.HF_MIRROR) listOf(mirror, original) else listOf(original, mirror)
    }

    fun redirectHosts(source: ModelDownloadSource): Set<String> = when (source.id) {
        ModelDownloadSourceId.HUGGING_FACE -> huggingFaceHosts
        ModelDownloadSourceId.HF_MIRROR -> huggingFaceHosts + "hf-mirror.com"
    }
}
