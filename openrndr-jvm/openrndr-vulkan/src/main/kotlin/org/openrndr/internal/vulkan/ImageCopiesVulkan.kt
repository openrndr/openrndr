package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK13.*
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.glcommon.clipCopyRectangles
import org.openrndr.internal.glcommon.copyRectangleShader
import org.openrndr.math.Vector2
import org.openrndr.math.Vector4
import org.openrndr.shape.IntRectangle

/** [rectangle] of [level] and [layer] of [image], top-down as the rectangles of copies in the OpenGL driver */
internal class ImageRegion(val image: VulkanImage, val level: Int, val layer: Int, val rectangle: IntRectangle)

/**
 * Copies [source] to [target]. Unscaled copies of equal formats are clipped to the levels and copied with
 * vkCmdCopyImage, all others are blitted, mirrored by negative sizes, with [filter] for normalized and floating point
 * colors and nearest filtering for integer colors. Images are stored bottom row first, the top-down rectangles are
 * flipped for both.
 */
internal fun copyImage(
    driver: DriverVulkan,
    source: ImageRegion,
    sourceType: ColorType,
    target: ImageRegion,
    targetType: ColorType,
    filter: MagnifyingFilter
) {
    val sourceLevel = IntRectangle(0, 0, source.image.levelWidth(source.level), source.image.levelHeight(source.level))
    val targetLevel = IntRectangle(0, 0, target.image.levelWidth(target.level), target.image.levelHeight(target.level))
    val s = source.rectangle
    val t = target.rectangle
    val scaled = s.width != t.width || s.height != t.height
    val mirrored = s.width < 0 || s.height < 0 || t.width < 0 || t.height < 0
    val sourceInteger = sourceType.colorSampling != ColorSampling.NORMALIZED && !sourceType.isFloat
    val targetInteger = targetType.colorSampling != ColorSampling.NORMALIZED && !targetType.isFloat
    require(sourceInteger == targetInteger) { "integer colors can only be copied to integer colors" }

    val sameImage = source.image === target.image
    val sourceLayout = if (sameImage) VK_IMAGE_LAYOUT_GENERAL else VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL
    val targetLayout = if (sameImage) VK_IMAGE_LAYOUT_GENERAL else VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL

    if (!scaled && !mirrored && source.image.format == target.image.format) {
        val (cs, ct) = clipCopyRectangles(s, t, sourceLevel, targetLevel) ?: return
        driver.transfer { cmd ->
            source.image.prepare(cmd, sourceLayout)
            if (!sameImage) target.image.prepare(cmd, targetLayout)
            stackPush().use { stack ->
                val region = VkImageCopy.calloc(1, stack)
                region[0]
                    .srcSubresource { it.aspectMask(source.image.aspect).mipLevel(source.level).baseArrayLayer(source.layer).layerCount(1) }
                    .srcOffset { it.x(cs.x).y(sourceLevel.height - cs.y - cs.height) }
                    .dstSubresource { it.aspectMask(target.image.aspect).mipLevel(target.level).baseArrayLayer(target.layer).layerCount(1) }
                    .dstOffset { it.x(ct.x).y(targetLevel.height - ct.y - ct.height) }
                    .extent { it.width(cs.width).height(cs.height).depth(1) }
                vkCmdCopyImage(cmd, source.image.image, sourceLayout, target.image.image, targetLayout, region)
            }
        }
        return
    }

    val linear = filter == MagnifyingFilter.LINEAR && !sourceInteger &&
            driver.device.supportsBlit(source.image.format, true)
    require(driver.device.supportsBlit(source.image.format, false) && driver.device.supportsBlit(target.image.format, false)) {
        "the Vulkan device can't blit between the formats of these color buffers"
    }
    driver.transfer { cmd ->
        source.image.prepare(cmd, sourceLayout)
        if (!sameImage) target.image.prepare(cmd, targetLayout)
        stackPush().use { stack ->
            val blit = VkImageBlit.calloc(1, stack)
            blit[0]
                .srcSubresource { it.aspectMask(source.image.aspect).mipLevel(source.level).baseArrayLayer(source.layer).layerCount(1) }
                .dstSubresource { it.aspectMask(target.image.aspect).mipLevel(target.level).baseArrayLayer(target.layer).layerCount(1) }
            blit[0].srcOffsets(0).set(s.x, sourceLevel.height - s.y - s.height, 0)
            blit[0].srcOffsets(1).set(s.x + s.width, sourceLevel.height - s.y, 1)
            blit[0].dstOffsets(0).set(t.x, targetLevel.height - t.y - t.height, 0)
            blit[0].dstOffsets(1).set(t.x + t.width, targetLevel.height - t.y, 1)
            vkCmdBlitImage(
                cmd, source.image.image, sourceLayout, target.image.image, targetLayout, blit,
                if (linear) VK_FILTER_LINEAR else VK_FILTER_NEAREST
            )
        }
    }
}

/**
 * Records the blits that make the levels after the first of all layers of [image] from the level before each, with
 * [filter]. The image is in the transfer source layout after.
 */
internal fun generateMipmaps(cmd: VkCommandBuffer, image: VulkanImage, filter: Int) {
    image.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
    stackPush().use { stack ->
        val blit = VkImageBlit.calloc(1, stack)
        for (level in 1 until image.levels) {
            // the level before is written, it is read by this blit
            image.transition(
                cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_READ_BIT,
                level - 1, 1
            )
            blit[0]
                .srcSubresource { it.aspectMask(image.aspect).mipLevel(level - 1).layerCount(image.layers) }
                .dstSubresource { it.aspectMask(image.aspect).mipLevel(level).layerCount(image.layers) }
            blit[0].srcOffsets(0).set(0, 0, 0)
            blit[0].srcOffsets(1).set(image.levelWidth(level - 1), image.levelHeight(level - 1), image.levelDepth(level - 1))
            blit[0].dstOffsets(0).set(0, 0, 0)
            blit[0].dstOffsets(1).set(image.levelWidth(level), image.levelHeight(level), image.levelDepth(level))
            vkCmdBlitImage(
                cmd, image.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, image.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                blit, filter
            )
        }
    }
    image.transition(
        cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
        VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
        VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_READ_BIT,
        image.levels - 1, 1
    )
    image.layout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL
}

/**
 * Resolves the samples of [source] to [target], of one sample, of the same format, without scaling. The rectangles are
 * clipped to the levels.
 */
internal fun resolveImage(driver: DriverVulkan, source: ImageRegion, target: ImageRegion) {
    val sourceLevel = IntRectangle(0, 0, source.image.levelWidth(source.level), source.image.levelHeight(source.level))
    val targetLevel = IntRectangle(0, 0, target.image.levelWidth(target.level), target.image.levelHeight(target.level))
    val (cs, ct) = clipCopyRectangles(source.rectangle, target.rectangle, sourceLevel, targetLevel) ?: return
    driver.transfer { cmd ->
        source.image.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
        target.image.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
        stackPush().use { stack ->
            val region = VkImageResolve.calloc(1, stack)
            region[0]
                .srcSubresource { it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(source.level).baseArrayLayer(source.layer).layerCount(1) }
                .srcOffset { it.x(cs.x).y(sourceLevel.height - cs.y - cs.height) }
                .dstSubresource { it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(target.level).baseArrayLayer(target.layer).layerCount(1) }
                .dstOffset { it.x(ct.x).y(targetLevel.height - ct.y - ct.height) }
                .extent { it.width(cs.width).height(cs.height).depth(1) }
            vkCmdResolveImage(cmd, source.image.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, target.image.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region)
        }
    }
}

private var copyRectangleFilter: Filter? = null
private var copyRectangleFilterDriver: Driver? = null

/**
 * Copies by drawing [sourceRectangle] of level [fromLevel] of [source] to [targetRectangle] of level [toLevel] of
 * [target], filtered with [filter], for copies to multisampled color buffers, which can't be copied to otherwise. As
 * the OpenGL driver draws scaled copies.
 */
internal fun drawCopy(
    source: ColorBufferVulkan,
    target: ColorBufferVulkan,
    fromLevel: Int,
    toLevel: Int,
    sourceRectangle: IntRectangle,
    targetRectangle: IntRectangle,
    filter: MagnifyingFilter
) {
    require(source.type.colorSampling == ColorSampling.NORMALIZED && target.type.colorSampling == ColorSampling.NORMALIZED) {
        "integer color buffers can only be copied to color buffers of the same format and type, without scaling"
    }
    val writeTarget = renderTarget(target.width shr toLevel, target.height shr toLevel, target.contentScale, multisample = target.multisample) {
        colorBuffer(target, toLevel)
    }
    writeTarget.setBlendMode(0, BlendMode.REPLACE)
    val previousMin = source.filterMin
    val previousMag = source.filterMag
    source.filter(
        when (filter) {
            MagnifyingFilter.NEAREST -> if (source.levels > 1) MinifyingFilter.NEAREST_MIPMAP_NEAREST else MinifyingFilter.NEAREST
            MagnifyingFilter.LINEAR -> if (source.levels > 1) MinifyingFilter.LINEAR_MIPMAP_NEAREST else MinifyingFilter.LINEAR
        },
        filter
    )
    val copy = copyRectangleFilter.takeIf { copyRectangleFilterDriver === Driver.instance }
        ?: Filter(filterShaderFromCode(copyRectangleShader, "copy-rectangle")).apply {
            untrack()
            copyRectangleFilter = this
            copyRectangleFilterDriver = Driver.instance
        }
    copy.parameters["sourceRectangle"] = Vector4(
        sourceRectangle.x.toDouble(), sourceRectangle.y.toDouble(), sourceRectangle.width.toDouble(), sourceRectangle.height.toDouble()
    )
    copy.parameters["targetRectangle"] = Vector4(
        targetRectangle.x.toDouble(), targetRectangle.y.toDouble(), targetRectangle.width.toDouble(), targetRectangle.height.toDouble()
    )
    copy.parameters["sourceLevelSize"] = Vector2(source.image.levelWidth(fromLevel).toDouble(), source.image.levelHeight(fromLevel).toDouble())
    copy.parameters["targetLevelSize"] = Vector2(target.image.levelWidth(toLevel).toDouble(), target.image.levelHeight(toLevel).toDouble())
    copy.parameters["sourceLevel"] = fromLevel.toDouble()
    copy.apply(arrayOf<ColorBuffer>(source), writeTarget)
    source.filter(previousMin, previousMag)
    writeTarget.detachColorAttachments()
    writeTarget.destroy()
}
