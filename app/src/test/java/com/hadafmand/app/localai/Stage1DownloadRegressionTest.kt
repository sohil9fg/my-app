package com.hadafmand.app.localai

import com.hadafmand.app.core.localai.model.*
import com.hadafmand.app.core.localai.security.LocalAiCryptoProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage1DownloadRegressionTest {
    @get:Rule val temp = TemporaryFolder()
    private val crypto = object : LocalAiCryptoProvider {
        override val isHardwareKeystoreBacked = false
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray) = plaintext.copyOf()
        override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray) = ciphertext.copyOf()
    }
    private fun payload(): ByteArray = ByteArray(4096) { (it % 251).toByte() }.also { "LITERTLM".toByteArray().copyInto(it) }
    private fun spec(bytes: ByteArray) = ModelCatalog.QWEN3_0_6B_INT4.copy(
        id = "stage1-test", fileName = "stage1.litertlm", fileSizeBytes = bytes.size.toLong(),
        sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
    private fun store() = ModelStorageManager(temp.newFolder(), crypto)
    private fun source(s: ModelSpec) = ModelDownloadSources.forSpec(s, ModelDownloadSourceId.HUGGING_FACE, false)

    @Test fun actualCdnIsAllowedButLookalikesAndDowngradesStayBlocked() {
        val d = ModelDownloader(store())
        assertTrue(d.validateUrlAllowed("https://us.aws.cdn.hf.co/xet-bridge-us/object").isSuccess)
        listOf("https://evil.us.aws.cdn.hf.co/x", "https://us.aws.cdn.hf.co.evil.test/x",
            "http://us.aws.cdn.hf.co/x", "https://name:secret@us.aws.cdn.hf.co/x",
            "https://us.aws.cdn.hf.co:444/x").forEach { assertTrue(it, d.validateUrlAllowed(it).isFailure) }
    }

    @Test fun resetsRetryFromTheSavedOffsetAndVerifyTheExactArtifact() = runBlocking {
        val data = payload(); val s = spec(data); val st = store()
        val ranges = mutableListOf<Long>(); val waits = mutableListOf<Long>()
        val client = object : ModelHttpClient {
            override fun openGet(url: String, rangeStartByte: Long): HttpDownloadStream {
                ranges += rangeStartByte
                if (ranges.size == 1) {
                    val input = object : InputStream() {
                        var pos = 0
                        override fun read(): Int = throw UnsupportedOperationException()
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (pos >= 1024) throw IOException("reset")
                            val n = minOf(len, 1024 - pos); data.copyInto(b, off, pos, pos + n); pos += n; return n
                        }
                    }
                    return HttpDownloadStream(200, data.size.toLong(), null, input) {}
                }
                return HttpDownloadStream(206, data.size - rangeStartByte, null,
                    ByteArrayInputStream(data.copyOfRange(rangeStartByte.toInt(), data.size)),
                    contentRange = "bytes $rangeStartByte-${data.lastIndex}/${data.size}") {}
            }
        }
        val d = ModelDownloader(st, client, retryDelay = { waits += it }, jitter = { it })
        val result = d.downloadWithRetry(s, { false }, source(s))
        assertTrue(result.toString(), result.isSuccess)
        assertEquals(listOf(0L, 1024L), ranges)
        assertEquals(2000L, waits.sum())
        assertArrayEquals(data, result.getOrThrow().readBytes())
        val installed = ModelInstaller(st, ModelValidator(minValidFileBytes = 256)).installDownloadedArtifact(s, result.getOrThrow())
        assertTrue(installed is ModelInstallResult.Success)
        assertEquals(s.sha256, (installed as ModelInstallResult.Success).record.sha256Hex)
    }

    @Test fun ignoredRangeComparesPrefixAndAppendsOnlyTheTail() = runBlocking {
        val data = payload(); val s = spec(data); val st = store()
        st.stagingPartFile(s.id).writeBytes(data.copyOf(1500))
        val d = ModelDownloader(st, object : ModelHttpClient {
            override fun openGet(url: String, rangeStartByte: Long): HttpDownloadStream {
                assertEquals(1500L, rangeStartByte)
                return HttpDownloadStream(200, data.size.toLong(), null, ByteArrayInputStream(data)) {}
            }
        })
        assertArrayEquals(data, d.downloadToStaging(s).getOrThrow().readBytes())
    }

    @Test fun wrongPrefixAndWrongRangeCannotModifySavedBytes() = runBlocking {
        val data = payload(); val s = spec(data)
        for (badRange in listOf(false, true)) {
            val st = store(); val old = data.copyOf(1024); st.stagingPartFile(s.id).writeBytes(old)
            val corrupted = data.copyOf().also { it[500] = 99 }
            val d = ModelDownloader(st, object : ModelHttpClient {
                override fun openGet(url: String, rangeStartByte: Long) = if (badRange)
                    HttpDownloadStream(206, 3072, null, ByteArrayInputStream(data.copyOfRange(1024,4096)), contentRange = "bytes 0-3071/4096") {}
                else HttpDownloadStream(200, data.size.toLong(), null, ByteArrayInputStream(corrupted)) {}
            })
            assertTrue(d.downloadToStaging(s).isFailure)
            assertArrayEquals(old, st.stagingPartFile(s.id).readBytes())
        }
    }

    @Test fun claimedRangeEndAndBodyLengthAreBothEnforced() = runBlocking {
        val data = payload(); val s = spec(data); val st = store()
        st.stagingPartFile(s.id).writeBytes(data.copyOf(1024))
        val d = ModelDownloader(st, object : ModelHttpClient {
            override fun openGet(url: String, rangeStartByte: Long) = HttpDownloadStream(206, -1, null,
                ByteArrayInputStream(data.copyOfRange(1024,4096)), contentRange = "bytes 1024-2047/4096") {}
        })
        assertTrue(d.downloadToStaging(s).isFailure)
        assertArrayEquals(data.copyOf(1024), st.stagingPartFile(s.id).readBytes())
    }

    @Test fun encodingMismatchAndUnauthorizedRedirectAreNeverRetried() = runBlocking {
        for (redirect in listOf(false,true)) {
            val data=payload(); val s=spec(data); var calls=0
            val d=ModelDownloader(store(),object: ModelHttpClient {
                override fun openGet(url: String,rangeStartByte: Long): HttpDownloadStream {
                    calls++
                    return if (redirect) HttpDownloadStream(302,0,"https://evil.example/model",null) {}
                    else HttpDownloadStream(200,data.size.toLong(),null,ByteArrayInputStream(data),contentEncoding="gzip") {}
                }
            },retryDelay={ fail("must not retry") })
            assertTrue(d.downloadWithRetry(s,{false},source(s)).isFailure)
            assertEquals(1,calls)
        }
    }

    @Test fun fallbackChangesProviderButNeverArtifactIdentity() = runBlocking {
        val data=payload();val s=spec(data);val urls=mutableListOf<String>()
        val d=ModelDownloader(store(),object: ModelHttpClient {
            override fun openGet(url: String,rangeStartByte: Long):HttpDownloadStream {
                urls+=url
                if (url.startsWith("https://huggingface.co/")) throw IOException("timeout")
                return HttpDownloadStream(200,data.size.toLong(),null,ByteArrayInputStream(data)) {}
            }
        },retryDelay={},jitter={0})
        val sources=ModelDownloadSources.forSpec(s,ModelDownloadSourceId.HUGGING_FACE,true)
        assertTrue(d.downloadWithRetry(s,{false},sources).isSuccess)
        assertEquals(3,urls.size)
        assertTrue(urls.last().startsWith("https://hf-mirror.com/"))
        assertTrue(sources.all { it.url.contains(s.immutableRevision!!) })
    }

    @Test fun longRetryAfterPausesInsteadOfHammeringTheServer() = runBlocking {
        val data=payload();val s=spec(data);var calls=0
        val d=ModelDownloader(store(),object:ModelHttpClient {
            override fun openGet(url:String,rangeStartByte:Long):HttpDownloadStream {
                calls++;return HttpDownloadStream(429,0,null,null,retryAfter="120") {}
            }
        },retryDelay={fail("must honor long retry-after as a pause")})
        assertTrue(d.downloadWithRetry(s,{false},source(s)).isFailure)
        assertEquals(1,calls)
        assertEquals(ModelDownloadStatus.PAUSED,d.progressFlow.value[s.id]?.status)
    }

    @Test fun userCancelDuringBackoffStopsAndDeletesOnlyAfterWriterReleased() = runBlocking {
        val data=payload();val s=spec(data);val st=store();val entered=CompletableDeferred<Unit>();val resume=CompletableDeferred<Unit>()
        val d=ModelDownloader(st,object:ModelHttpClient {
            override fun openGet(url:String,rangeStartByte:Long):HttpDownloadStream = throw IOException("offline")
        },retryDelay={entered.complete(Unit);resume.await()},jitter={1000})
        val task=async(Dispatchers.Default) { d.downloadWithRetry(s,{false},source(s)) }
        entered.await();d.requestCancel(s.id);resume.complete(Unit)
        assertTrue(task.await().isFailure)
        assertFalse(st.stagingPartFile(s.id).exists())
        assertEquals(ModelDownloadStatus.CANCELLED,d.progressFlow.value[s.id]?.status)
    }

    @Test fun verifiedPinsAreExactAndUnpinnedArtifactsStayDisabled() {
        assertEquals("e6687177e00897731e7716267eebd4eba0dde7c2", ModelCatalog.QWEN3_0_6B_INT4.immutableRevision)
        assertEquals(344_671_744L, ModelCatalog.QWEN3_0_6B_INT4.fileSizeBytes)
        assertEquals("03e7da1eb1108b50dffaa9bb52cc7bcbad2eb0c66ca990267f480c1e545d2856",ModelCatalog.QWEN3_0_6B_INT4.sha256)
        assertEquals("0243cfa30742de1eb0d43e143199439b32e99260", ModelCatalog.SMOLVLM2_500M.immutableRevision)
        assertEquals(363085824L,ModelCatalog.SMOLVLM2_500M.fileSizeBytes)
        assertEquals("7b432bbc0a5c54ba15ecb2f039a7711c1cfb1fe38badec01397a076b5043f74e",ModelCatalog.SMOLVLM2_500M.sha256)
        assertEquals("60257f9f1d00ca1f24cc5ce3b829b4139be1ca2b", ModelCatalog.QWEN2_5_1_5B_Q8.immutableRevision)
        assertEquals(1597922856L,ModelCatalog.QWEN2_5_1_5B_Q8.fileSizeBytes)
        assertEquals("c4a9b7289365ab80fe599b844b77ad253eb3c53fb0e5d963d699146a6f01255e",ModelCatalog.QWEN2_5_1_5B_Q8.sha256)
        assertTrue(ModelCatalog.QWEN3_0_6B_INT4.isRecommendedDefault)
        assertFalse(ModelCatalog.QWEN3_0_6B_INT8.isRecommendedDefault)
        assertEquals(2048,ModelCatalog.QWEN3_0_6B_INT4.initialContextLengthTokens)
        assertEquals(256,ModelCatalog.QWEN3_0_6B_INT4.maxOutputTokens)
        assertEquals(1,ModelCatalog.SMOLVLM2_500M.maxImagesPerSession)
        listOf(ModelCatalog.QWEN3_0_6B_INT4,ModelCatalog.SMOLVLM2_500M,ModelCatalog.QWEN2_5_1_5B_Q8).forEach {
            assertTrue(it.canDirectDownload)
            assertFalse(it.copy(sha256=null).canDirectDownload)
            assertFalse(it.copy(immutableRevision="main").canDirectDownload)
        }
    }
}
