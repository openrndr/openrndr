@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package org.openrndr.webgl

import io.github.oshai.kotlinlogging.KotlinLogging
import js.buffer.ArrayBuffer
import js.numbers.JsInt
import js.numbers.JsNumbers.toJsFloat
import js.numbers.JsNumbers.toJsInt
import js.numbers.JsNumbers.toKotlinInt
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.math.*
import web.gl.*
import web.gl.WebGL2RenderingContext as GL

private val logger = KotlinLogging.logger { }
inline fun GL.checkErrors(msg: String = "") {
    if ((Driver.instance as DriverWebGL).enableErrorChecking) {
        val e = getError()
        if (e != NO_ERROR) {
            val m = when (e) {
                INVALID_ENUM -> "Invalid enum"
                INVALID_VALUE -> "Invalid value"
                INVALID_OPERATION -> "Invalid operation"
                INVALID_FRAMEBUFFER_OPERATION -> "Invalid framebuffer operation"
                OUT_OF_MEMORY -> "Out of memory"
                CONTEXT_LOST_WEBGL -> "Context lost webgl"
            }
            error("$m: $msg")
        }
    }
}

data class ActiveUniform(val name: String, val size: Int, val type: GLenum)

class ShaderWebGL(
    val context: GL,
    val program: WebGLProgram,
    val activeUniforms: Map<String, ActiveUniform>,
    override val session: Session?
) : Shader {

    override var textureBindings: TextureBindings = TextureBindings()

    @OptIn(ExperimentalWasmJsInterop::class)
    companion object {
        fun create(
            context: GL,
            vertexShader: VertexShaderWebGL,
            fragmentShader: FragmentShaderWebGL,
            @Suppress("UNUSED_PARAMETER") name: String,
            session: Session?
        ): ShaderWebGL {
            logger.debug { "creating shader from $vertexShader $fragmentShader" }

            val program = context.createProgram()
            context.checkErrors()
            context.attachShader(program, vertexShader.shaderObject)
            context.checkErrors()
            context.attachShader(program, fragmentShader.shaderObject)
            context.checkErrors()
            context.linkProgram(program)
            context.checkErrors()
            val linkStatus = context.getProgramParameter(program, LINK_STATUS)

            val activeUniformCount =
                context.getProgramParameter(program, ACTIVE_UNIFORMS)?.unsafeCast<JsInt>()?.toKotlinInt() ?: 0
            context.checkErrors()
            val activeUniforms = (0 until activeUniformCount).mapNotNull {
                val activeUniform = context.getActiveUniform(program, it.toJsUInt())
                context.checkErrors()
                if (activeUniform != null) {
                    ActiveUniform(activeUniform.name, activeUniform.size, activeUniform.type)
                } else {
                    null
                }
            }

            return ShaderWebGL(context, program, activeUniforms.associateBy { it.name }, session)
        }
    }

    var userShader = false


    // The locations of a linked program do not change, and asking the browser for one is slow: they are asked for
    // once. A draw looks up all its attributes and uniforms.
    private val attributeLocations = HashMap<String, Int>()
    private val uniformLocations = HashMap<String, WebGLUniformLocation?>()

    fun attributeIndex(name: String): Int {
        attributeLocations[name]?.let { return it }
        val index = context.getAttribLocation(program, name)
        context.checkErrors()
        if (index == -1) {
            logger.warn { "missing attribute $name" }
            //console.warn("missing attribute $name")
        }
        attributeLocations[name] = index
        return index
    }

    override val types: Set<ShaderType> = setOf(ShaderType.FRAGMENT, ShaderType.VERTEX)

    override fun begin() {
        context.useProgram(program)
        context.checkErrors("ShaderWebGL.begin(), useProgram($program)")
    }

    override fun end() {
        context.useProgram(null as WebGLProgram?)
        context.checkErrors("ShaderWebGL.end(), useProgram(null)")
    }

    fun uniformIndex(uniform: String): WebGLUniformLocation? {
        // also the uniforms that the program does not have, which are asked for as often
        val known = uniformLocations[uniform]
        if (known != null || uniformLocations.containsKey(uniform)) return known
        val index = context.getUniformLocation(program, uniform)
        context.checkErrors("ShaderWebGL.uniformIndex($uniform), getUniformLocation($program, $uniform)")
        uniformLocations[uniform] = index
        return index
    }

    override fun hasUniform(name: String): Boolean {
        return uniformIndex(name) != null
    }

    override fun createBlock(blockName: String): UniformBlock? {
        error("uniform blocks are not supported by WebGL")
    }

    override fun blockLayout(blockName: String): UniformBlockLayout? {
        error("uniform blocks are not supported by WebGL")
    }

    override fun block(blockName: String, block: UniformBlock) {
        error("uniform blocks are not supported by WebGL")
    }

    override fun uniform(name: String, value: Matrix33) {
        val index = uniformIndex(name)
        if (index != null) {
            context.uniformMatrix3fv(index, false, value.toFloat32Array(), 0.0, 0.toJsUInt())
            context.checkErrors("$name $value")
        }
    }

    override fun uniform(name: String, value: Matrix44) {
        context.checkErrors("older error persists")
        val index = uniformIndex(name)
        if (index != null) {
            context.uniformMatrix4fv(index, false, value.toFloat32Array(), 0.0, 0.toJsUInt())
            context.checkErrors("$name $value")
        }
    }

    override fun uniform(name: String, value: ColorRGBa) {
        val index = uniformIndex(name)
        if (index != null) {
            // shaders work with linear colors, like the GL3 back-end
            context.uniform4fv(index, value.toLinear().toFloat32Array(), 0.0, 0.toJsUInt())
            context.checkErrors("$name $value")
        }
    }

    override fun uniform(name: String, value: Vector4) {
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform4fv(index, value.toFloat32Array(), 0.0, 0.toJsUInt())
            context.checkErrors("$name $value")
        }
    }

    override fun uniform(name: String, value: Vector3) {
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform3fv(index, value.toFloat32Array(), 0.0, 0.toJsUInt())
            context.checkErrors("$name $value")
        }
    }

    override fun uniform(name: String, value: Vector2) {
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform2fv(index, value.toFloat32Array(), 0.0, 0.toJsUInt())
            context.checkErrors()
        }
    }

    override fun uniform(name: String, value: IntVector4) {
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform4i(index, value.x, value.y, value.z, value.w)
            context.checkErrors()
        }
    }

    override fun uniform(name: String, value: IntVector3) {
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform3i(index, value.x, value.y, value.z)
            context.checkErrors()
        }
    }

    override fun uniform(name: String, value: IntVector2) {
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform2i(index, value.x, value.y)
            context.checkErrors()
        }
    }

    override fun uniform(name: String, value: BooleanVector4) {
        uniform(name, value.toIntVector4())
        context.checkErrors()
    }

    override fun uniform(name: String, value: BooleanVector3) {
        uniform(name, value.toIntVector3())
        context.checkErrors()
    }

    override fun uniform(name: String, value: BooleanVector2) {
        uniform(name, value.toIntVector2())
        context.checkErrors()
    }

    override fun uniform(name: String, x: Float, y: Float, z: Float, w: Float) {
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform4f(index, x, y, z, w)
            context.checkErrors()
        }
    }

    override fun uniform(name: String, x: Float, y: Float, z: Float) {
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform3f(index, x, y, z)
            context.checkErrors()
        }
    }

    override fun uniform(name: String, x: Float, y: Float) {
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform2f(index, x, y)
            context.checkErrors()
        }
    }

    override fun uniform(name: String, value: Float) {
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform1f(index, value)
            context.checkErrors()
        }
    }

    override fun uniform(name: String, value: Double) {
        val index = uniformIndex(name)

        val activeUniform = activeUniforms[name]
        if (index != null) {
            require(activeUniform != null) {
                "no active uniform for $name"
            }
        }
        if (index != null && activeUniform != null) {
            when (activeUniform.type) {
                INT -> context.uniform1i(index, value.toInt())
                FLOAT -> context.uniform1f(index, value.toFloat())
            }

            context.checkErrors("$name $value (float)")
        }
    }

    override fun uniform(name: String, value: Int) {
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform1i(index, value)
            context.checkErrors("$name $value (int)")
        }
    }

    override fun uniform(name: String, value: Boolean) {
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform1i(index, if (value) 1 else 0)
            context.checkErrors("$name $value")
        }
    }

    override fun uniform(name: String, value: Array<Matrix33>) {
        val floatValues = Float32List(ArrayBuffer(value.size * 3 * 3))
        var offset = 0
        for (j in value.indices) {
            val mf = value[j].toFloat32Array()
            for (i in 0 until 9) {
                floatValues[offset] = mf[i]
                offset++
            }
        }
        val index = uniformIndex(name)
        if (index != null) {
            context.uniformMatrix3fv(index, false, floatValues, 0.0, 0.toJsUInt())
            context.checkErrors("$name $value")
        }
    }

    override fun uniform(name: String, value: Array<Matrix44>) {
        val floatValues = Float32List(ArrayBuffer(value.size * 4 * 4))
        var offset = 0
        for (j in value.indices) {
            val mf = value[j].toFloat32Array()
            for (i in 0 until 16) {
                floatValues[offset] = mf[i]
                offset++
            }
        }
        val index = uniformIndex(name)
        if (index != null) {
            context.uniformMatrix4fv(index, false, floatValues, 0.0, 0.toJsUInt())
            context.checkErrors("$name $value")
        }

    }

    override fun buffer(name: String, indexBuffer: IndexBuffer) {
        TODO("Not yet implemented")
    }

    override fun buffer(name: String, vertexBuffer: VertexBuffer) {
        error("WebGL 2.0 does not support ssbos")
    }

    override fun buffer(name: String, shaderStorageBuffer: ShaderStorageBuffer) {
        error("WebGL 2.0 does not support ssbos")
    }

    override fun buffer(name: String, counterBuffer: AtomicCounterBuffer) {
        error("WebGL 2.0 does not support ssbos")
    }

    override fun uniform(name: String, value: Array<Vector4>) {
        val floatValues = Float32List(ArrayBuffer(value.size * 4 * 4))
        for (i in value.indices) {
            floatValues[i * 4] = value[i].x.toFloat().toJsFloat()
            floatValues[i * 4 + 1] = value[i].y.toFloat().toJsFloat()
            floatValues[i * 4 + 2] = value[i].z.toFloat().toJsFloat()
            floatValues[i * 4 + 3] = value[i].w.toFloat().toJsFloat()
        }
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform4fv(index, floatValues)
            context.checkErrors("$name $value")
        }
    }

    override fun uniform(name: String, value: Array<Vector3>) {
        val floatValues = Float32List(ArrayBuffer(value.size * 4 * 3))
        for (i in value.indices) {
            floatValues[i * 3] = value[i].x.toFloat().toJsFloat()
            floatValues[i * 3 + 1] = value[i].y.toFloat().toJsFloat()
            floatValues[i * 3 + 2] = value[i].z.toFloat().toJsFloat()
        }
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform3fv(index, floatValues)
            context.checkErrors("$name $value")
        }
    }

    override fun uniform(name: String, value: Array<Vector2>) {
        val floatValues = Float32List(ArrayBuffer(value.size * 4 * 2))
        for (i in value.indices) {
            floatValues[i * 3] = value[i].x.toFloat().toJsFloat()
            floatValues[i * 3 + 1] = value[i].y.toFloat().toJsFloat()
        }

        val index = uniformIndex(name)
        if (index != null) {
            context.uniform3fv(index, floatValues)
            context.checkErrors("$name $value")
        }
    }

    override fun uniform(name: String, value: Array<IntVector4>) {
        val intValues = Int32List(ArrayBuffer(value.size * 4 * 4))
        for (i in value.indices) {
            intValues[i * 4] = value[i].x.toJsInt()
            intValues[i * 4 + 1] = value[i].y.toJsInt()
            intValues[i * 4 + 2] = value[i].z.toJsInt()
            intValues[i * 4 + 3] = value[i].w.toJsInt()
        }
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform4iv(index, intValues)
            context.checkErrors("$name $value")
        }
    }

    override fun uniform(name: String, value: Array<IntVector3>) {
        val intValues = Int32List(ArrayBuffer(value.size * 4 * 3))
        for (i in value.indices) {
            intValues[i * 3] = value[i].x.toJsInt()
            intValues[i * 3 + 1] = value[i].y.toJsInt()
            intValues[i * 3 + 2] = value[i].z.toJsInt()
        }
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform3iv(index, intValues)
            context.checkErrors("$name $value")
        }
    }

    override fun uniform(name: String, value: Array<IntVector2>) {
        val intValues = Int32List(ArrayBuffer(value.size * 4 * 2))
        for (i in value.indices) {
            intValues[i * 2] = value[i].x.toJsInt()
            intValues[i * 2 + 1] = value[i].y.toJsInt()
        }
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform2iv(index, intValues)
            context.checkErrors("$name $value")
        }
    }

    override fun uniform(name: String, value: Array<ColorRGBa>) {

        val floatValues = Float32List(ArrayBuffer(value.size * 4))
        for (i in value.indices) {
            val lin = value[i].toLinear()
            floatValues[i * 4] = lin.r.toFloat().toJsFloat()
            floatValues[i * 4 + 1] = lin.g.toFloat().toJsFloat()
            floatValues[i * 4 + 2] = lin.b.toFloat().toJsFloat()
            floatValues[i * 4 + 3] = lin.alpha.toFloat().toJsFloat()
        }
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform4fv(index, floatValues)
            context.checkErrors("$name $value")
        }
    }

    override fun uniform(name: String, value: Array<Double>) {
        val floatValues = Float32List(ArrayBuffer(value.size * 4))
        for (i in value.indices) {
            floatValues[i] = value[i].toFloat().toJsFloat()
        }
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform1fv(index, floatValues, 0.0, 0.toJsUInt())
            context.checkErrors("$name $value")
        }
    }

    override fun uniform(name: String, value: FloatArray) {
        val floatValues = Float32List(ArrayBuffer(value.size * 4))
        for (i in value.indices) {
            floatValues[i] = value[i].toJsFloat()

        }
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform1fv(index, floatValues, 0.0, 0.toJsUInt())
            context.checkErrors("$name $value")
        }
    }

    override fun uniform(name: String, value: IntArray) {
        val intValues = Int32List(ArrayBuffer(value.size * 4))
        for (i in value.indices) {
            intValues[i] = value[i].toJsInt()
        }
        val index = uniformIndex(name)
        if (index != null) {
            context.uniform1iv(index, intValues, 0.0, 0.toJsUInt())
            context.checkErrors("$name $value")
        }
    }

    private var destroyed = false

    override fun destroy() {
        if (!destroyed) {
            context.deleteProgram(program)
            context.checkErrors()
            destroyed = true
            session?.untrack(this)
        }
    }

    override fun image(name: String, image: Int, imageBinding: ImageBinding) {
        error("image bindings are not supported by WebGL")
    }

    override fun image(name: String, image: Int, imageBinding: Array<out ImageBinding>) {
        error("image bindings are not supported by WebGL")
    }
}