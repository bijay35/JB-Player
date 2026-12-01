package com.omniplay.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Last-resort video thumbnailer: decodes one frame with the hardware decoder onto a
 * SurfaceTexture (the same output path playback uses) and reads it back through OpenGL.
 *
 * Needed on TVs whose decoders refuse the CPU-buffer mode that the system thumbnailer and
 * MediaMetadataRetriever use (e.g. Realtek with 4K HEVC / Dolby Vision or odd frame sizes).
 * Not thread-safe: call from a single background thread.
 */
object FrameGrabber {

    private const val TIMEOUT_US = 10_000L
    private const val MAX_DECODE_MS = 5_000L

    fun grab(context: Context, location: String, targetWidth: Int = 480): Bitmap? {
        val extractor = MediaExtractor()
        try {
            val uri = Uri.parse(location)
            if (uri.scheme.isNullOrEmpty()) extractor.setDataSource(location)
            else extractor.setDataSource(context, uri, null)

            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return null
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            val w = format.getInteger(MediaFormat.KEY_WIDTH)
            val h = format.getInteger(MediaFormat.KEY_HEIGHT)
            if (w <= 0 || h <= 0) return null
            val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
            // Decode in stored orientation; we rotate the bitmap ourselves (avoids decoder rotation quirks).
            format.setInteger(MediaFormat.KEY_ROTATION, 0)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            val seekUs = if (durationUs > 0) minOf(3_000_000L, durationUs / 10) else 0L
            extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val outW = targetWidth
            val outH = (targetWidth.toLong() * h / w).toInt().coerceAtLeast(1)
            val gl = GlReader(outW, outH)
            try {
                // Dolby Vision (e.g. iPhone 4K/120): a TV may have no DV decoder for that resolution/rate.
                // iPhone DV is profile 8, which carries a normal HEVC base layer, so fall back to decoding that.
                val attempts = mutableListOf(format to mime)
                if (mime == MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION) attempts += hevcBaseLayer(format, w, h) to MediaFormat.MIMETYPE_VIDEO_HEVC
                // Portrait-shaped frames (e.g. 2160x3840) can exceed a decoder's advertised height while
                // still decoding fine: describe them landscape and let the decoder take the size from the stream.
                if (h > w) {
                    val baseMime = if (mime == MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION) MediaFormat.MIMETYPE_VIDEO_HEVC else mime
                    val swapped = if (baseMime == MediaFormat.MIMETYPE_VIDEO_HEVC) hevcBaseLayer(format, h, w)
                    else MediaFormat.createVideoFormat(baseMime, h, w).also { f ->
                        for (key in listOf("csd-0", "csd-1", "csd-2")) if (format.containsKey(key)) f.setByteBuffer(key, format.getByteBuffer(key))
                    }
                    attempts += swapped to baseMime
                }
                var frame: Bitmap? = null
                for ((f, m) in attempts) {
                    extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    frame = try { decodeOneFrame(extractor, f, m, gl) } catch (_: Exception) { null }
                    if (frame != null) break
                }
                frame ?: return null
                return if (rotation % 360 == 0) frame else {
                    Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
                        .also { if (it != frame) frame.recycle() }
                }
            } finally {
                gl.release()
            }
        } catch (e: Throwable) {
            return null
        } finally {
            extractor.release()
        }
    }

    /** Same stream described as plain HEVC (codec config data and colour info carried over). */
    private fun hevcBaseLayer(dv: MediaFormat, w: Int, h: Int): MediaFormat {
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, w, h)
        for (key in listOf("csd-0", "csd-1", "csd-2")) if (dv.containsKey(key)) f.setByteBuffer(key, dv.getByteBuffer(key))
        for (key in listOf(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.KEY_COLOR_RANGE)) {
            if (dv.containsKey(key)) f.setInteger(key, dv.getInteger(key))
        }
        f.setInteger(MediaFormat.KEY_ROTATION, 0)
        return f
    }

    private fun decodeOneFrame(extractor: MediaExtractor, format: MediaFormat, mime: String, gl: GlReader): Bitmap? {
        val name = try { MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format) } catch (_: Exception) { null }
        val codec = if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createDecoderByType(mime)
        try {
            codec.configure(format, gl.surface, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            val deadline = System.currentTimeMillis() + MAX_DECODE_MS
            while (System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIdx >= 0) {
                    val hasFrame = info.size > 0 || (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0
                    codec.releaseOutputBuffer(outIdx, hasFrame)
                    if (hasFrame && gl.awaitFrame(2_000)) return gl.read()
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return null
                }
            }
            return null
        } finally {
            try { codec.stop() } catch (_: Exception) { }
            codec.release()
        }
    }

    /** Off-screen EGL pbuffer + external OES texture that the decoder renders into. */
    private class GlReader(private val width: Int, private val height: Int) {
        private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private val context: EGLContext
        private val eglSurface: EGLSurface
        private val texture: Int
        private val surfaceTexture: SurfaceTexture
        val surface: Surface
        private val callbackThread = HandlerThread("frame-grabber").apply { start() }
        private val lock = Object()
        private var frameAvailable = false
        private val program: Int

        init {
            val version = IntArray(2)
            EGL14.eglInitialize(display, version, 0, version, 1)
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            EGL14.eglChooseConfig(
                display, intArrayOf(
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_NONE
                ), 0, configs, 0, 1, count, 0
            )
            context = EGL14.eglCreateContext(
                display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            )
            eglSurface = EGL14.eglCreatePbufferSurface(
                display, configs[0], intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE), 0
            )
            EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)

            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            texture = tex[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            surfaceTexture = SurfaceTexture(texture).apply {
                setDefaultBufferSize(width, height)
                setOnFrameAvailableListener({
                    synchronized(lock) { frameAvailable = true; lock.notifyAll() }
                }, Handler(callbackThread.looper))
            }
            surface = Surface(surfaceTexture)
            program = buildProgram()
        }

        fun awaitFrame(timeoutMs: Long): Boolean {
            val end = System.currentTimeMillis() + timeoutMs
            synchronized(lock) {
                while (!frameAvailable) {
                    val left = end - System.currentTimeMillis()
                    if (left <= 0) return false
                    lock.wait(left)
                }
                frameAvailable = false
            }
            surfaceTexture.updateTexImage()
            return true
        }

        fun read(): Bitmap {
            val m = FloatArray(16)
            surfaceTexture.getTransformMatrix(m)
            GLES20.glViewport(0, 0, width, height)
            GLES20.glUseProgram(program)
            val quad = floatBuffer(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f)
            val aPos = GLES20.glGetAttribLocation(program, "aPos")
            val aTex = GLES20.glGetAttribLocation(program, "aTex")
            quad.position(0)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(aPos)
            quad.position(2)
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(aTex)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTex"), 1, false, m, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            val pixels = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN)
            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
            pixels.rewind()
            val upsideDown = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            upsideDown.copyPixelsFromBuffer(pixels)
            // GL's origin is bottom-left: flip vertically.
            return Bitmap.createBitmap(upsideDown, 0, 0, width, height, Matrix().apply { preScale(1f, -1f) }, false)
                .also { upsideDown.recycle() }
        }

        fun release() {
            surface.release()
            surfaceTexture.release()
            GLES20.glDeleteProgram(program)
            GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, eglSurface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
            callbackThread.quitSafely()
        }

        private fun floatBuffer(vararg v: Float) =
            ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(v); position(0) }

        private fun buildProgram(): Int {
            fun shader(type: Int, src: String) = GLES20.glCreateShader(type).also {
                GLES20.glShaderSource(it, src)
                GLES20.glCompileShader(it)
            }
            val vs = shader(
                GLES20.GL_VERTEX_SHADER,
                """
                attribute vec4 aPos;
                attribute vec4 aTex;
                uniform mat4 uTex;
                varying vec2 vTex;
                void main() { gl_Position = aPos; vTex = (uTex * aTex).xy; }
                """.trimIndent()
            )
            val fs = shader(
                GLES20.GL_FRAGMENT_SHADER,
                """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 vTex;
                uniform samplerExternalOES sTex;
                void main() { gl_FragColor = texture2D(sTex, vTex); }
                """.trimIndent()
            )
            return GLES20.glCreateProgram().also {
                GLES20.glAttachShader(it, vs)
                GLES20.glAttachShader(it, fs)
                GLES20.glLinkProgram(it)
                GLES20.glDeleteShader(vs)
                GLES20.glDeleteShader(fs)
            }
        }
    }
}
