package org.openrndr.internal.gl3

import org.openrndr.internal.glcommon.ColorBufferShadowGLCommon

/** the shadow of a color buffer of the OpenGL driver */
class ColorBufferShadowGL3(colorBuffer: ColorBufferGL3) :
    ColorBufferShadowGLCommon(colorBuffer, { colorBuffer.destroyShadow() })
