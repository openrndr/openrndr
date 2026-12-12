import org.openrndr.draw.*
import kotlin.test.Test
import kotlin.test.assertTrue

/** the sRGB DXT and BPTC types are compressed types, as the linear ones */
class TestCompressedTypesGL3 : AbstractApplicationTestFixture() {
    @Test
    fun `sRGB DXT and BPTC types are compressed`() {
        for (type in listOf(ColorType.DXT1_SRGB, ColorType.DXT3_SRGB, ColorType.DXT5_SRGB, ColorType.BPTC_UNORM_SRGB)) {
            assertTrue(type.compressed, "$type is compressed")
        }
    }
}
