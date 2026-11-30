package org.openrndr.internal.gl3

import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import java.nio.ByteBuffer
import kotlin.math.pow

class ArrayTextureGL3(
    val resourceId : Long,
    val target: Int,
    val texture: Int,
    override val width: Int,
    override val height: Int,
    override val layers: Int,
    override val format: ColorFormat,
    override val type: ColorType,
    override val levels: Int,
    override val session: Session?
) : ArrayTexture() {

    companion object {
        fun create(width: Int, height: Int, layers: Int, format: ColorFormat, type: ColorType, levels: Int, session: Session?): ArrayTextureGL3 {
            glActiveTexture(GL_TEXTURE0)
            val current = glGetInteger(GL_TEXTURE_BINDING_2D_ARRAY)
            val maximumLayers = glGetInteger(GL_MAX_ARRAY_TEXTURE_LAYERS)
            if (layers > maximumLayers) {
                throw IllegalArgumentException("layers ($layers) exceeds maximum of $maximumLayers")
            }
            val texture = glGenTextures()

            val storageMode = when {
                Driver.capabilities.textureStorage -> TextureStorageModeGL.STORAGE
                else -> TextureStorageModeGL.IMAGE
            }

            glBindTexture(GL_TEXTURE_2D_ARRAY, texture)
            checkGLErrors()

            when (storageMode) {
                TextureStorageModeGL.IMAGE -> {
                    for (level in 0 until levels) {
                        val div = 1 shr level
                        glTexImage3D(GL_TEXTURE_2D_ARRAY,
                                level, internalFormat(format, type).first,
                                width / div, height / div, layers,
                                0, GL_RGBA, GL_UNSIGNED_BYTE, null as ByteBuffer?)

                        checkGLErrors()
                    }
                }
                TextureStorageModeGL.STORAGE -> {
                    glTexStorage3D(GL_TEXTURE_2D_ARRAY, levels, internalFormat(format, type).first, width, height, layers)
                    checkGLErrors()
                }
            }
            if (levels > 1) {
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, levels - 1)
                checkGLErrors()
            }

            glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_MIN_FILTER, MinifyingFilter.LINEAR.toGLFilter())
            glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_MAG_FILTER, MagnifyingFilter.LINEAR.toGLFilter())
            checkGLErrors()
            glBindTexture(GL_TEXTURE_2D_ARRAY, current)
            return ArrayTextureGL3(DriverGL3.generateResourceId(), GL_TEXTURE_2D_ARRAY, texture, width, height, layers, format, type, levels, session)
        }
    }

    override fun fill(color: ColorRGBa, layer: Int, level: Int) {

        require(layer < layers)
        require(level < levels)

        @Suppress("SpellCheckingInspection") val lcolor = color.toLinear()
        val floatColorData = floatArrayOf(
            lcolor.r.toFloat(),
            lcolor.g.toFloat(),
            lcolor.b.toFloat(),
            lcolor.alpha.toFloat()
        )
        when {
            (Driver.glVersion < DriverVersionGL.GL_VERSION_4_4 || Driver.glType == DriverTypeGL.GLES) -> {

                @Suppress("SpellCheckingInspection") val lwidth = (width / 2.0.pow(level.toDouble())).toInt()
                @Suppress("SpellCheckingInspection") val lheight = (height / 2.0.pow(level.toDouble())).toInt()
                val writeTarget = renderTarget(lwidth, lheight, 1.0) {
                    this.arrayTexture(this@ArrayTextureGL3, layer, level)
                } as RenderTargetGL3

                writeTarget.bind()
                glClearBufferfv(GL_COLOR, 0, floatColorData)
                debugGLErrors()
                writeTarget.unbind()

                writeTarget.detachColorAttachments()
                writeTarget.destroy()
            }

            else -> {
                glClearTexSubImage(
                    texture,
                    level,
                    0,
                    0,
                    layer,
                    width,
                    height,
                    1,
                    ColorFormat.RGBa.glFormat(),
                    ColorType.FLOAT32.glType(),
                    floatColorData
                )
                debugGLErrors()
            }
        }
    }

    internal fun glFormat(): Int {
        return internalFormat(format, type).first
    }

    override fun destroy() {
        session?.untrack(this)
        glDeleteTextures(texture)
        checkGLErrors()
    }

    override fun write(layer: Int, buffer: ByteBuffer, sourceFormat: ColorFormat, sourceType: ColorType, level: Int) {
        bound {
            val div = 1 shl level
            if (sourceType.compressed) {
                glCompressedTexSubImage3D(target, level, 0, 0, layer, width / div, height / div, 1, compressedType(sourceFormat, sourceType), buffer)
                glFlush()
                glFinish()
                debugGLErrors()
            } else {
                glTexSubImage3D(target, level, 0, 0, layer, width / div, height / div, 1, sourceFormat.glFormat(), sourceType.glType(), buffer)
                debugGLErrors()
            }
            debugGLErrors()
        }
    }

    override fun copyTo(layer: Int, target: ColorBuffer, fromLevel: Int, toLevel: Int) {
        if (target.multisample == BufferMultisample.Disabled) {
            val fromDiv = 1 shl fromLevel
            val toDiv = 1 shl toLevel
            val readTarget = renderTarget(width / fromDiv, height / fromDiv, 1.0) {
                arrayTexture(this@ArrayTextureGL3, layer, fromLevel)
            } as RenderTargetGL3

            target as ColorBufferGL3
            readTarget.bind()
            glReadBuffer(GL_COLOR_ATTACHMENT0)
            target.bound {
                glCopyTexSubImage2D(target.target, toLevel, 0, 0, 0, 0, target.width / toDiv, target.height / toDiv)
                debugGLErrors()
            }
            readTarget.unbind()

            readTarget.detachColorAttachments()
            readTarget.destroy()
        } else {
            throw IllegalArgumentException("cannot copy to multisample target")
        }
    }

    override fun copyTo(layer: Int, target: ArrayTexture, targetLayer: Int, fromLevel: Int, toLevel: Int) {
        val fromDiv = 1 shl fromLevel
        val toDiv = 1 shl toLevel
        val readTarget = renderTarget(width / fromDiv, height / fromDiv, 1.0) {
            arrayTexture(this@ArrayTextureGL3, layer, fromLevel)
        } as RenderTargetGL3

        target as ArrayTextureGL3
        readTarget.bind()
        glReadBuffer(GL_COLOR_ATTACHMENT0)
        target.bound {
            glCopyTexSubImage3D(target.target, toLevel, 0, 0, targetLayer, 0, 0, target.width / toDiv, target.height / toDiv)
            debugGLErrors()
        }
        readTarget.unbind()

        readTarget.detachColorAttachments()
        readTarget.destroy()
    }


    override fun read(layer: Int, buffer: ByteBuffer, level: Int) {
        TODO()
    }

    override var wrapU: WrapMode
        get() = TODO("not implemented") //To change initializer of created properties use File | Settings | File Templates.
        set(value) {
            bound {
                glTexParameteri(target, GL_TEXTURE_WRAP_S, value.glWrap())
            }
        }

    override var wrapV: WrapMode
        get() = TODO("not implemented") //To change initializer of created properties use File | Settings | File Templates.
        set(value) {
            bound {
                glTexParameteri(target, GL_TEXTURE_WRAP_T, value.glWrap())
            }
        }

    override var filterMin: MinifyingFilter
        get() = TODO("not implemented")
        set(value) {
            bound {
                glTexParameteri(target, GL_TEXTURE_MIN_FILTER, value.toGLFilter())
            }
        }

    override var filterMag: MagnifyingFilter
        get() = TODO("not implemented")
        set(value) {
            bound {
                glTexParameteri(target, GL_TEXTURE_MAG_FILTER, value.toGLFilter())
            }
        }

    override var flipV: Boolean = false

    override fun generateMipmaps() {
        bound {
            glGenerateMipmap(target)
        }
    }

    internal fun bound(f: ArrayTextureGL3.() -> Unit) {
        glActiveTexture(GL_TEXTURE0)
        val current = glGetInteger(GL_TEXTURE_BINDING_2D_ARRAY)
        glBindTexture(target, texture)
        this.f()
        glBindTexture(target, current)
    }

    override fun close() {
        destroy()
    }
}