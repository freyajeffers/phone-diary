package com.jeffers.phonediary.media

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.spec.SecretKeySpec

class MediaCaptureControllerTest {
    private val request =
        MediaCaptureGuard.Request(
            id = "request-1",
            kind = MediaCaptureGuard.Kind.PHOTO,
            requestedAtMillis = System.currentTimeMillis(),
            expiresAtMillis = System.currentTimeMillis() + 60_000,
            nonce = "nonce-1",
        )

    @Test
    fun `successful capture uploads then records and removes both staging files`() =
        runBlocking {
            val workDir = Files.createTempDirectory("media-controller").toFile()
            val order = CopyOnWriteArrayList<String>()
            val backend =
                object : MediaCaptureBackend {
                    override suspend fun capture(
                        kind: MediaCaptureGuard.Kind,
                        output: File,
                        projectionConsent: android.content.Intent?,
                        deadlineMillis: Long,
                    ) {
                        output.writeText("captured")
                        delay(5)
                    }
                }
            val result =
                MediaCaptureController(
                    backend = backend,
                    uploader =
                        object : MediaArtifactUploader {
                            override suspend fun upload(
                                encryptedFile: File,
                                contentType: String,
                            ): String {
                                assertTrue(encryptedFile.exists())
                                order += "upload"
                                return "media/server-named"
                            }
                        },
                    recorder =
                        MediaArtifactRecorder { id, _ ->
                            assertEquals("request-1", id)
                            order += "record"
                        },
                    encryptionKey = SecretKeySpec(ByteArray(32) { 7 }, "AES"),
                ).capture(request, collectionConsented = true, killSwitchOn = { false }, workDir = workDir)

            assertTrue(result.isSuccess)
            assertEquals(listOf("upload", "record"), order)
            assertEquals(0, workDir.listFiles()?.size ?: 0)
        }

    @Test
    fun `kill switch aborts backend and never uploads or records`() =
        runBlocking {
            val workDir = Files.createTempDirectory("media-controller-kill").toFile()
            var aborted = false
            var captureStarted = false
            var uploads = 0
            val result =
                MediaCaptureController(
                    backend =
                        object : MediaCaptureBackend {
                            override suspend fun capture(
                                kind: MediaCaptureGuard.Kind,
                                output: File,
                                projectionConsent: android.content.Intent?,
                                deadlineMillis: Long,
                            ) {
                                captureStarted = true
                                while (!aborted) delay(5)
                            }

                            override fun abort() {
                                aborted = true
                            }
                        },
                    uploader =
                        object : MediaArtifactUploader {
                            override suspend fun upload(
                                encryptedFile: File,
                                contentType: String,
                            ): String {
                                uploads++
                                return "not-uploaded"
                            }
                        },
                    encryptionKey = SecretKeySpec(ByteArray(32) { 9 }, "AES"),
                ).capture(
                    request,
                    collectionConsented = true,
                    // The switch turns on once capture is running. Comparing wall-clock
                    // milliseconds against the request's creation time flaked whenever
                    // more than 10 ms passed before decide(): the guard refused before the
                    // backend ever started, so abort() was never called.
                    killSwitchOn = { captureStarted },
                    workDir = workDir,
                )

            assertFalse(result.isSuccess)
            assertTrue(aborted)
            assertEquals(0, uploads)
            assertEquals(0, workDir.listFiles()?.size ?: 0)
        }
}
