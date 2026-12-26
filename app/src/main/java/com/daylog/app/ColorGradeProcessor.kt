package com.daylog.app

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executor

/**
 * CameraX effect that routes Preview and VideoCapture through [ColorGradeProcessor]
 * so the selected color grade is previewed live and baked directly into the saved `.mp4`.
 */
class ColorGradeCameraEffect(
    val processor: ColorGradeProcessor,
    errorListener: (Throwable) -> Unit
) : CameraEffect(
    PREVIEW or VIDEO_CAPTURE,
    processor.glExecutor,
    processor,
    errorListener
)

/**
 * Real-time OpenGL ES 2.0 [SurfaceProcessor] applying automatic GPU color grading
 * to both live preview and encoded video frames with zero extra storage or post-processing delay.
 */
class ColorGradeProcessor(
    initialFilter: VideoFilter = VideoFilter.ORIGINAL
) : SurfaceProcessor {

    @Volatile
    var activeFilterId: Int = initialFilter.shaderId

    private val glThread = HandlerThread("DayLog-ColorGradeGL").apply { start() }
    private val glHandler = Handler(glThread.looper)

    val glExecutor: Executor = Executor { command ->
        if (Thread.currentThread() == glThread) {
            command.run()
        } else {
            glHandler.post(command)
        }
    }

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var dummySurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var programHandle: Int = 0
    private var texId: Int = 0
    private var positionLoc: Int = 0
    private var texCoordLoc: Int = 0
    private var texMatrixLoc: Int = 0
    private var textureLoc: Int = 0
    private var filterIdLoc: Int = 0

    private var inputSurfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private var releaseActiveInput: (() -> Unit)? = null
    private val outputSurfaces = LinkedHashMap<SurfaceOutput, EGLSurface>()

    private val textureMatrix = FloatArray(16)
    private val outputMatrix = FloatArray(16)

    private var isInitialized = false
    private var isReleased = false

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_COORDS)
            position(0)
        }

    private val quadTexCoords: FloatBuffer = ByteBuffer
        .allocateDirect(TEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(TEX_COORDS)
            position(0)
        }

    init {
        glExecutor.execute {
            try {
                initGl()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize OpenGL color-grading pipeline", e)
            }
        }
    }

    override fun onInputSurface(request: SurfaceRequest) {
        if (isReleased) {
            request.willNotProvideSurface()
            return
        }
        if (!isInitialized) {
            try {
                initGl()
            } catch (e: Exception) {
                Log.e(TAG, "Unable to initialize GL for input surface", e)
                request.willNotProvideSurface()
                return
            }
        }

        releaseInputSurface()

        val size = request.resolution
        val surfaceTexture = SurfaceTexture(texId).apply {
            setDefaultBufferSize(size.width, size.height)
            setOnFrameAvailableListener({ renderLatestFrame() }, glHandler)
        }
        val surface = Surface(surfaceTexture)
        inputSurfaceTexture = surfaceTexture
        inputSurface = surface
        var cleanedUp = false

        request.provideSurface(surface, glExecutor) {
            if (cleanedUp) return@provideSurface
            cleanedUp = true
            surfaceTexture.setOnFrameAvailableListener(null)
            surfaceTexture.release()
            surface.release()
            if (inputSurfaceTexture === surfaceTexture) {
                inputSurfaceTexture = null
                inputSurface = null
            }
        }
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        if (isReleased || !isInitialized) {
            surfaceOutput.close()
            return
        }

        val surface = surfaceOutput.getSurface(glExecutor) {
            val eglSurface = outputSurfaces.remove(surfaceOutput)
            if (eglSurface != null && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                makeCurrentDummy()
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
            }
            surfaceOutput.close()
        }

        val eglSurface = try {
            createWindowSurface(surface)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create EGLSurface for output", e)
            surfaceOutput.close()
            return
        }
        outputSurfaces[surfaceOutput] = eglSurface
    }

    fun release() {
        glExecutor.execute {
            if (isReleased) return@execute
            isReleased = true

            releaseInputSurface()

            val iterator = outputSurfaces.entries.iterator()
            while (iterator.hasNext()) {
                val (output, eglSurface) = iterator.next()
                iterator.remove()
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglDestroySurface(eglDisplay, eglSurface)
                }
                output.close()
            }

            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                makeCurrentDummy()
                if (programHandle != 0) {
                    GLES20.glDeleteProgram(programHandle)
                    programHandle = 0
                }
                if (texId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(texId), 0)
                    texId = 0
                }
                if (dummySurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, dummySurface)
                    dummySurface = EGL14.EGL_NO_SURFACE
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
                EGL14.eglTerminate(eglDisplay)
                eglDisplay = EGL14.EGL_NO_DISPLAY
            }
            isInitialized = false
            glThread.quitSafely()
        }
    }

    private fun releaseInputSurface() {
        val cleanup = releaseActiveInput
        releaseActiveInput = null
        if (cleanup != null) {
            cleanup()
        } else {
            inputSurfaceTexture?.setOnFrameAvailableListener(null)
            inputSurfaceTexture?.release()
            inputSurfaceTexture = null
            inputSurface?.release()
            inputSurface = null
        }
    }

    private fun renderLatestFrame() {
        if (isReleased || !isInitialized) return
        val surfaceTexture = inputSurfaceTexture ?: return

        try {
            makeCurrentDummy()
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(textureMatrix)
        } catch (e: Exception) {
            Log.w(TAG, "Skipping frame update: ${e.message}")
            return
        }

        val timestampNanos = surfaceTexture.timestamp
        val filterId = activeFilterId

        for ((surfaceOutput, eglSurface) in outputSurfaces) {
            try {
                if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                    Log.w(TAG, "eglMakeCurrent failed for output surface")
                    continue
                }

                val size = surfaceOutput.size
                GLES20.glViewport(0, 0, size.width, size.height)

                surfaceOutput.updateTransformMatrix(outputMatrix, textureMatrix)

                GLES20.glUseProgram(programHandle)

                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
                GLES20.glUniform1i(textureLoc, 0)
                GLES20.glUniformMatrix4fv(texMatrixLoc, 1, false, outputMatrix, 0)
                GLES20.glUniform1i(filterIdLoc, filterId)

                GLES20.glEnableVertexAttribArray(positionLoc)
                GLES20.glVertexAttribPointer(positionLoc, 2, GLES20.GL_FLOAT, false, 0, quadVertices)

                GLES20.glEnableVertexAttribArray(texCoordLoc)
                GLES20.glVertexAttribPointer(texCoordLoc, 2, GLES20.GL_FLOAT, false, 0, quadTexCoords)

                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                GLES20.glDisableVertexAttribArray(positionLoc)
                GLES20.glDisableVertexAttribArray(texCoordLoc)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

                EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, timestampNanos)
                EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            } catch (e: Exception) {
                Log.w(TAG, "Failed drawing frame to output: ${e.message}")
            }
        }
    }

    private fun initGl() {
        if (isInitialized) return

        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "Unable to get EGL14 display" }

        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            "Unable to initialize EGL14"
        }

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(
            EGL14.eglChooseConfig(
                eglDisplay,
                configAttribs,
                0,
                configs,
                0,
                configs.size,
                numConfigs,
                0
            ) && numConfigs[0] > 0
        ) { "Unable to find recordable EGLConfig" }
        eglConfig = configs[0]

        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(
            eglDisplay,
            eglConfig,
            EGL14.EGL_NO_CONTEXT,
            contextAttribs,
            0
        )
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "Failed to create EGLContext" }

        val pbufferAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE
        )
        dummySurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttribs, 0)
        check(dummySurface != EGL14.EGL_NO_SURFACE) { "Failed to create dummy pbuffer surface" }
        makeCurrentDummy()

        programHandle = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        positionLoc = GLES20.glGetAttribLocation(programHandle, "aPosition")
        texCoordLoc = GLES20.glGetAttribLocation(programHandle, "aTexCoord")
        texMatrixLoc = GLES20.glGetUniformLocation(programHandle, "uTexMatrix")
        textureLoc = GLES20.glGetUniformLocation(programHandle, "uTexture")
        filterIdLoc = GLES20.glGetUniformLocation(programHandle, "uFilterId")

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        texId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        isInitialized = true
    }

    private fun createWindowSurface(surface: Surface): EGLSurface {
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        val eglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay,
            eglConfig,
            surface,
            surfaceAttribs,
            0
        )
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "Failed to create EGL window surface" }
        return eglSurface
    }

    private fun makeCurrentDummy() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY &&
            dummySurface != EGL14.EGL_NO_SURFACE &&
            eglContext != EGL14.EGL_NO_CONTEXT
        ) {
            EGL14.eglMakeCurrent(eglDisplay, dummySurface, dummySurface, eglContext)
        }
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        val program = GLES20.glCreateProgram()
        check(program != 0) { "Could not create GL program" }
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] != GLES20.GL_TRUE) {
            val info = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            error("GL program link failed: $info")
        }
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        check(shader != 0) { "Could not create shader type $type" }
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] != GLES20.GL_TRUE) {
            val info = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            error("Shader compile failed: $info")
        }
        return shader
    }

    companion object {
        private const val TAG = "ColorGradeProcessor"
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private val QUAD_COORDS = floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f
        )

        private val TEX_COORDS = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )

        private const val VERTEX_SHADER = """
            uniform mat4 uTexMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            varying vec2 vScreenUv;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
                vScreenUv = aTexCoord.xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;

            uniform samplerExternalOES uTexture;
            uniform int uFilterId;
            varying vec2 vTexCoord;
            varying vec2 vScreenUv;

            float getLuma(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }

            vec3 adjustSaturation(vec3 c, float sat) {
                float l = getLuma(c);
                return mix(vec3(l), c, sat);
            }

            vec3 sCurveContrast(vec3 c, float strength) {
                vec3 smoothC = c * c * (3.0 - 2.0 * c);
                return mix(c, smoothC, strength);
            }

            float softVignette(vec2 uv, float strength) {
                vec2 p = uv - 0.5;
                float d = dot(p, p);
                return clamp(1.0 - d * strength, 0.55, 1.0);
            }

            void main() {
                vec4 src = texture2D(uTexture, vTexCoord);
                vec3 c = src.rgb;

                if (uFilterId == 1) {
                    // Cinema: teal shadows, warm golden highlights, filmic S-curve
                    c = sCurveContrast(c, 0.42);
                    float l = getLuma(c);
                    vec3 shadows = vec3(-0.04, 0.03, 0.06);
                    vec3 highlights = vec3(0.06, 0.025, -0.045);
                    c += mix(shadows, highlights, smoothstep(0.18, 0.82, l));
                    c = adjustSaturation(c, 1.08);
                    c *= softVignette(vScreenUv, 0.35);
                } else if (uFilterId == 2) {
                    // Warm: golden hour amber glow & soft lift
                    c = c * 0.96 + vec3(0.02);
                    c *= vec3(1.08, 1.02, 0.88);
                    c = adjustSaturation(c, 1.16);
                    c = sCurveContrast(c, 0.22);
                } else if (uFilterId == 3) {
                    // Cool: crisp slate-blue cinematic tone
                    c *= vec3(0.91, 0.99, 1.10);
                    c = sCurveContrast(c, 0.30);
                    c = adjustSaturation(c, 0.94);
                } else if (uFilterId == 4) {
                    // Vivid: punchy contrast & vibrant color separation
                    c = sCurveContrast(c, 0.38);
                    c = adjustSaturation(c, 1.38);
                    c = pow(max(c, vec3(0.0001)), vec3(0.96));
                } else if (uFilterId == 5) {
                    // Vintage: faded matte blacks, nostalgic sepia cast & vignette
                    c = c * 0.84 + vec3(0.06, 0.05, 0.03);
                    vec3 sepia = vec3(
                        dot(c, vec3(0.393, 0.769, 0.189)),
                        dot(c, vec3(0.349, 0.686, 0.168)),
                        dot(c, vec3(0.272, 0.534, 0.131))
                    );
                    c = mix(c, sepia, 0.42);
                    c *= softVignette(vScreenUv, 0.65);
                } else if (uFilterId == 6) {
                    // Moody: deep shadows, restrained saturation, subtle cool tint
                    c = sCurveContrast(c, 0.55);
                    c = adjustSaturation(c, 0.72);
                    c *= vec3(0.92, 0.95, 1.02);
                    c = pow(max(c, vec3(0.0001)), vec3(1.10));
                    c *= softVignette(vScreenUv, 0.75);
                } else if (uFilterId == 7) {
                    // B&W: high-contrast classic monochrome film
                    float l = getLuma(c);
                    vec3 mono = vec3(l);
                    mono = sCurveContrast(mono, 0.58);
                    c = mono * softVignette(vScreenUv, 0.45);
                }

                gl_FragColor = vec4(clamp(c, 0.0, 1.0), src.a);
            }
        """
    }
}
