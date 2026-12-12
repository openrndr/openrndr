import org.lwjgl.vulkan.VK10.VK_API_VERSION_MAJOR
import org.lwjgl.vulkan.VK10.VK_API_VERSION_MINOR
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
        VulkanDevice().use { device ->
            val properties = DriverVulkan(device).properties
            assertTrue(properties.maxTextureSize == device.limits.maxImageDimension2D)
            assertTrue(properties.maxRenderTargetSamples >= 4)
            assertTrue(properties.hasComputeShaders)
            assertTrue(properties.hasZeroToOneDepth)
        }
    }
}
