package org.openrndr.draw

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue


class TestVertexFormat {
    @Test
    fun testNoLayout() {
        val f0 = vertexFormat {
            position(3)
        }
        assertEquals(12, f0.size)
        assertEquals(0, f0.items[0].offset)

        val f1 = vertexFormat {
            position(3)
            normal(3)
        }
        assertEquals(0, f1.items[0].offset)
        assertEquals(12, f1.items[1].offset)
        assertEquals(24, f1.size)

        val f2 = vertexFormat {
            textureCoordinate(2)
            position(3)
            normal(3)
        }
        assertEquals(0, f2.items[0].offset)
        assertEquals(8, f2.items[1].offset)
        assertEquals(20, f2.items[2].offset)
        assertEquals(32, f2.size)
    }

    @Test
    fun testStd430AutoLayout() {
        val f0 = vertexFormat(BufferAlignment.STD430) {
            position(3)
        }
        assertTrue(f0.isInStd430Layout)
        assertEquals(16, f0.size)

        val f1 = vertexFormat(BufferAlignment.STD430) {
            position(3)
            normal(3)
        }
        assertTrue(f1.isInStd430Layout)
        assertEquals(32, f1.size)

        val f2 = vertexFormat(BufferAlignment.STD430) {
            textureCoordinate(2)
            position(3)
            normal(3)
        }
        assertTrue(f2.isInStd430Layout)
        assertEquals(48, f2.size)
    }

    @Test
    fun testStd430LayoutCompliance() {
        val f0 = vertexFormat {
            position(3)
        }
        assertFalse(f0.isInStd430Layout)

        val f1 = vertexFormat {
            position(3)
            paddingFloat(1)
        }
        assertTrue(f1.isInStd430Layout)

        val f2 = vertexFormat {
            textureCoordinate(2)
            position(3)
        }
        assertFalse(f2.isInStd430Layout)


        val f3 = vertexFormat {
            textureCoordinate(2)
            position(3)
            padding(1)
        }
        assertFalse(f3.isInStd430Layout)

        val f4 = vertexFormat {
            textureCoordinate(2)
            paddingFloat(2)
            position(3)
            paddingFloat(1)
        }
        assertTrue(f4.isInStd430Layout)
    }

    @Test
    fun testStd430SizeUsesTheLargestAlignment() {
        // a vec3 followed by a float is 16 bytes, a multiple of the alignment of the float but not of the vec3
        val f0 = vertexFormat {
            position(3)
            attribute("weight", VertexElementType.FLOAT32)
            attribute("index", VertexElementType.FLOAT32)
        }
        assertFalse(f0.isInStd430Layout)
        assertEquals("the vertex size of 20 bytes is not a multiple of 16, the largest alignment of its items: add paddingFloat(3) at the end", f0.std430LayoutViolation())
    }

    @Test
    fun testStd430BytePadding() {
        val f0 = vertexFormat {
            textureCoordinate(2)
            padding(8)
            position(3)
            padding(4)
        }
        assertTrue(f0.isInStd430Layout)
        assertNull(f0.std430LayoutViolation())
    }

    @Test
    fun testStd430ViolationsNameTheItem() {
        val f0 = vertexFormat {
            textureCoordinate(2)
            position(3)
        }
        assertEquals("position (VECTOR3_FLOAT32) lies at offset 8, std430 aligns it to 16 bytes: add paddingFloat(2) before it", f0.std430LayoutViolation())

        val f1 = vertexFormat {
            attribute("color", VertexElementType.VECTOR4_UINT8)
        }
        assertEquals("color (VECTOR4_UINT8) has no std430 equivalent", f1.std430LayoutViolation())
    }
}
