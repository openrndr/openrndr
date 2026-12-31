/**
 * The shaders openrndr generates for rectangles with the default shade style, as the Vulkan driver receives them.
 */
const val generatedRectangleVertexShader = """#version 450
#extension GL_ARB_shader_viewport_layer_array : enable
#define OR_IN_OUT
#define OR_GL
#define OR_VULKAN

// <primitive-types> (ShadeStyleGLSL.kt)
#define d_vertex_buffer 0
#define d_image 1
#define d_circle 2
#define d_rectangle 3
#define d_font_image_map 4
#define d_expansion 5
#define d_fast_line 6
#define d_mesh_line 7
#define d_point 8
#define d_custom 9
#define d_slug 10
#define d_windfoil 11
#define d_primitive d_rectangle
// </primitive-types>


// <drawer-uniforms(true, false)> (ShadeStyleGLSL.kt)
            
  
    uniform mat4 u_modelNormalMatrix;
    uniform mat4 u_modelMatrix;
    uniform mat4 u_viewNormalMatrix;
    uniform mat4 u_viewMatrix;
    uniform mat4 u_projectionMatrix;
    uniform float u_contentScale;
    uniform float u_modelViewScalingFactor;
    uniform vec2 u_viewDimensions;

            
// </drawer-uniforms>
in vec3 a_position;
in vec3 a_normal;
in vec2 a_texCoord0;
in vec3 i_offset;
in vec2 i_dimensions;
in float i_rotation;
in vec4 i_fill;
in vec4 i_stroke;
in float i_strokeWeight;


out vec3 va_position;
out vec3 va_normal;
out vec2 va_texCoord0;
out vec3 vi_offset;
out vec2 vi_dimensions;
out float vi_rotation;
out vec4 vi_fill;
out vec4 vi_stroke;
out float vi_strokeWeight;

// <transform-varying-out> (ShadeStyleGLSL.kt)
out vec3 v_worldNormal;
out vec3 v_viewNormal;
out vec3 v_worldPosition;
out vec3 v_viewPosition;
out vec4 v_clipPosition;

flat out mat4 v_modelNormalMatrix;
// </transform-varying-out>
out vec3 v_objectPosition;

#define c_instance (gl_InstanceID)
#define c_element (0)


flat out int v_instance;
out vec3 v_boundsSize;
out vec2 v_local;
uniform float u_strokeAlignment;
uniform float u_smooth;
mat2 rotate2(float rotationInDegrees) {
    float r = radians(rotationInDegrees);
    float cr = cos(r);
    float sr = sin(r);
    return mat2(vec2(cr, sr), vec2(-sr, cr));
}

void main() {
    v_instance =  gl_InstanceID;
        va_position = a_position;
    va_normal = a_normal;
    va_texCoord0 = a_texCoord0;
vi_offset = i_offset;
vi_dimensions = i_dimensions;
vi_rotation = i_rotation;
vi_fill = i_fill;
vi_stroke = i_stroke;
vi_strokeWeight = i_strokeWeight;

    // <pre-Transform> (ShadeStyleGLSL.kt)
mat4 x_modelMatrix = u_modelMatrix;
mat4 x_viewMatrix = u_viewMatrix;
mat4 x_modelNormalMatrix = u_modelNormalMatrix;
mat4 x_viewNormalMatrix = u_viewNormalMatrix;
mat4 x_projectionMatrix = u_projectionMatrix;
// </pre-transform>
    vec3 x_normal = vec3(0.0, 0.0, 1.0);
    // the quad covers the part of the stroke outside of the rectangle plus a margin for anti-aliasing
    vec2 margin = vec2(i_strokeWeight * u_strokeAlignment) + u_smooth * vec2(1.25 / u_contentScale) / (u_modelViewScalingFactor);
    vec2 quadSize = i_dimensions + sign(i_dimensions) * margin * 2.0;
    v_local = (a_position.xy - vec2(0.5)) * quadSize;
    // texture coordinates span the bounds of the rectangle, not those of the quad
    va_texCoord0 = vec2(0.5) + (a_texCoord0 - vec2(0.5)) * abs(quadSize) / max(abs(i_dimensions), vec2(1E-6));
    vec2 rotatedPosition = rotate2(i_rotation) * v_local + vec2(0.5) * i_dimensions;

    vec3 x_position = vec3(rotatedPosition, 0.0) + i_offset;
    v_boundsSize = vec3(i_dimensions, 1.0);
    // the position before the model transform
    v_objectPosition = x_position;
    {

    }
    // <post-transform> (ShadeStyleGLSL.kt)
v_worldNormal = (x_modelNormalMatrix * vec4(x_normal,0.0)).xyz;
v_viewNormal = (x_viewNormalMatrix * vec4(v_worldNormal,0.0)).xyz;
v_worldPosition = (x_modelMatrix * vec4(x_position, 1.0)).xyz;
v_viewPosition = (x_viewMatrix * vec4(v_worldPosition, 1.0)).xyz;
v_clipPosition = x_projectionMatrix * vec4(v_viewPosition, 1.0);
v_modelNormalMatrix = x_modelNormalMatrix;
// </post-transform>
    gl_Position = v_clipPosition;
    }
    """

const val generatedRectangleFragmentShader = """#version 450

#define OR_IN_OUT
#define OR_GL
#define OR_VULKAN

// <primitive-types> (ShadeStyleGLSL.kt)
#define d_vertex_buffer 0
#define d_image 1
#define d_circle 2
#define d_rectangle 3
#define d_font_image_map 4
#define d_expansion 5
#define d_fast_line 6
#define d_mesh_line 7
#define d_point 8
#define d_custom 9
#define d_slug 10
#define d_windfoil 11
#define d_primitive d_rectangle
// </primitive-types>




// <drawer-uniforms(true, false)> (ShadeStyleGLSL.kt)
            
  
    uniform mat4 u_modelNormalMatrix;
    uniform mat4 u_modelMatrix;
    uniform mat4 u_viewNormalMatrix;
    uniform mat4 u_viewMatrix;
    uniform mat4 u_projectionMatrix;
    uniform float u_contentScale;
    uniform float u_modelViewScalingFactor;
    uniform vec2 u_viewDimensions;

            
// </drawer-uniforms>
in vec3 va_position;
in vec3 va_normal;
in vec2 va_texCoord0;
in vec3 vi_offset;
in vec2 vi_dimensions;
in float vi_rotation;
in vec4 vi_fill;
in vec4 vi_stroke;
in float vi_strokeWeight;


// <transform-varying-in> (ShadeStyleGLSL.kt)
in vec3 v_worldNormal;
in vec3 v_viewNormal;
in vec3 v_worldPosition;
in vec3 v_viewPosition;
in vec4 v_clipPosition;
flat in mat4 v_modelNormalMatrix;
// </transform-varying-in>
in vec3 v_objectPosition;

#ifndef OUTPUT_color
out vec4 o_color;
#endif


flat in int v_instance;
in vec3 v_boundsSize;
in vec2 v_local;
// the fraction of the stroke that lies outside of the outline: 0.0 inside, 0.5 centered, 1.0 outside
uniform float u_strokeAlignment;
// the join of the outer stroke corners: 0 miter, 1 bevel, 2 round
uniform int u_lineJoin;
uniform float u_miterLimit;
// 1.0 for anti-aliased edges, 0.0 for hard edges
uniform float u_smooth;
// 0: the stroke is painted over the fill, 1: the fill over the stroke
uniform int u_paintOrder;

// -- fragmentConstants
#define c_instance (v_instance)
#define c_element (0)
#define c_screenPosition (gl_FragCoord.xy / u_contentScale)
#define c_screenSize (u_viewDimensions)
#define c_contourPosition (0.0)
#define c_boundsPosition (vec3(va_texCoord0, 0.0))
#define c_boundsSize (v_boundsSize)
#define c_textureCoordinate (vec2(c_boundsPosition.x, 1.0 - c_boundsPosition.y))

// box filtered coverage of the interval [-halfExtent, halfExtent] for a pixel of size f centered at x
float intervalCoverage(float halfExtent, float x, float f) {
    return clamp(min(x + 0.5 * f, halfExtent) - max(x - 0.5 * f, -halfExtent), 0.0, f) / f;
}

float boxCoverage(vec2 halfExtents, vec2 p, vec2 f) {
    if (u_smooth != 0.0) {
        return intervalCoverage(halfExtents.x, p.x, f.x) * intervalCoverage(halfExtents.y, p.y, f.y);
    }
    // hard edges: a pixel is covered when its center is
    vec2 q = abs(p) - halfExtents;
    return (q.x <= 1E-3 * f.x && q.y <= 1E-3 * f.y) ? 1.0 : 0.0;
}

// coverage of the region with signed distance [d] (negative inside) for a pixel of size [f]
float edgeCoverage(float d, float f) {
    return u_smooth != 0.0 ? clamp(0.5 - d / f, 0.0, 1.0) : (d <= 1E-3 * f ? 1.0 : 0.0);
}

// coverage of the rectangle with half extents [halfSize] grown by [o], with its corners joined by [lineJoin]
float outsetCoverage(vec2 halfSize, float o, vec2 p, vec2 f, int lineJoin) {
    float box = boxCoverage(halfSize + vec2(o), p, f);
    if (lineJoin == 0 || o <= 0.0) {
        return box;
    }
    // position relative to the nearest corner of the rectangle
    vec2 c = abs(p) - halfSize;
    float pf = length(f) * 0.70710678;
    if (lineJoin == 2) {
        float d = length(max(c, vec2(0.0))) + min(max(c.x, c.y), 0.0) - o;
        return min(box, edgeCoverage(d, pf));
    } else if (lineJoin == 3) {
        // the miter is clipped perpendicular to the diagonal, at the miter limit times the outset from the corner
        float d = (c.x + c.y) * 0.70710678 - u_miterLimit * o;
        return min(box, edgeCoverage(d, pf));
    } else {
        float d = (c.x + c.y - o) * 0.70710678;
        return min(box, edgeCoverage(d, pf));
    }
}

void main(void) {
    vec4 x_fill = vi_fill;
    vec4 x_stroke = vi_stroke;
    float x_strokeWeight = vi_strokeWeight;
    {

    }
    // distances are in object units, a centered stroke is as in CSS/SVG, with mitered corners
    // the size of a pixel across the edges, fwidth() would overestimate it for rotated rectangles
    vec2 f = max(vec2(length(vec2(dFdx(v_local.x), dFdy(v_local.x))), length(vec2(dFdx(v_local.y), dFdy(v_local.y)))), vec2(1E-6));
    vec2 halfSize = abs(vi_dimensions) * 0.5;

    float fillCoverage = boxCoverage(halfSize, v_local, f);
    float outerCoverage = outsetCoverage(halfSize, x_strokeWeight * u_strokeAlignment, v_local, f, u_lineJoin);
    vec2 innerHalfSize = halfSize - vec2(x_strokeWeight * (1.0 - u_strokeAlignment));
    float innerCoverage = (innerHalfSize.x > 0.0 && innerHalfSize.y > 0.0) ? boxCoverage(innerHalfSize, v_local, f) : 0.0;
    float strokeCoverage = max(outerCoverage - innerCoverage, 0.0);
    if (u_smooth == 0.0 && fillCoverage == 0.0 && strokeCoverage == 0.0) {
        discard;
    }

    // the stroke is painted over the fill, or the fill over the stroke by the paint order
    float sa = strokeCoverage * x_stroke.a;
    float fa = fillCoverage * x_fill.a;
    vec4 final = vec4(0.0);
    if (u_paintOrder == 1) {
        final.rgb = x_fill.rgb * fa + x_stroke.rgb * sa * (1.0 - fa);
        final.a = fa + sa * (1.0 - fa);
    } else {
        final.rgb = x_stroke.rgb * sa + x_fill.rgb * fa * (1.0 - sa);
        final.a = sa + fa * (1.0 - sa);
    }

       o_color = final;
}
"""
