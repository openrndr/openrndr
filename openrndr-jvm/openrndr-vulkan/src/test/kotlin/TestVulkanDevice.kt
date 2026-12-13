import org.lwjgl.vulkan.VK10.VK_API_VERSION_MAJOR
import org.lwjgl.vulkan.VK10.VK_API_VERSION_MINOR
import org.openrndr.draw.*
import org.openrndr.draw.font.BufferAccess
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.internal.vulkan.VulkanDevice
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A headless Vulkan device can be made, on macOS with the MoltenVK that LWJGL ships
 */
class TestVulkanDevice {

    @Test
    fun `a device with a graphics queue is made`() {
        VulkanDevice().use { device ->
            val version = VK_API_VERSION_MAJOR(device.apiVersion) * 10 + VK_API_VERSION_MINOR(device.apiVersion)
            assertTrue(version >= 11, "Vulkan ${device.apiVersion}")
            assertTrue(device.deviceName.isNotEmpty())
            assertTrue(device.limits.maxImageDimension2D >= 4096)
        }
    }

    @Test
    fun `the driver reports the properties of the device`() {
        // the driver closes its device
        DriverVulkan(VulkanDevice()).use { driver ->
            val properties = driver.properties
            assertTrue(properties.maxTextureSize == driver.device.limits.maxImageDimension2D)
            assertTrue(properties.maxRenderTargetSamples >= 4)
            assertTrue(properties.hasComputeShaders)
            assertTrue(properties.hasZeroToOneDepth)
        }
    }

    @Test
    fun `what is not destroyed is destroyed with the device, destroying it after does nothing`() {
        val driver = DriverVulkan()
        Driver.driver = driver
        try {
            val vertices = vertexBuffer(vertexFormat { position(3) }, 3)
            val image = colorBuffer(4, 4, type = ColorType.FLOAT32)
            val style = computeStyle { computeTransform = "imageStore(p_image, ivec2(0), vec4(1.0));" }.also { it.image("image", image.imageBinding(0, BufferAccess.WRITE)) }
            style.execute(1, 1, 1)
            driver.close()
            vertices.destroy()
            image.destroy()
        } finally {
            Driver.driver = null
        }
    }
}
