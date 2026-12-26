package tv.projectivy.plugin.wallpaperprovider.bokeh

import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.GLES30.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Draws the scene for a loop position in 0..1. Every motion is periodic over that range, so
 * position 1 equals position 0 and the video repeats without a visible cut.
 * Must be created and used on a thread with a current GLES 3 context.
 */
class BokehScene(
    private val config: BokehConfig, private val width: Int, private val height: Int,
    photo: Bitmap? = null, private val grain: Float = 1f
) {

    private val aspect = width.toFloat() / height
    private val motion = Motion.create(config, aspect)
    private val shape = Program(SHAPE_VERTEX, SHAPE_FRAGMENT)
    private val finish = Program(FULL_VERTEX, FINISH_FRAGMENT)
    private val lava = if (motion is LavaMotion) Program(FULL_VERTEX, LAVA_FRAGMENT) else null
    private val blobs = FloatArray(LavaMotion.MAX_BLOBS * 4)
    private val blobInfo = FloatArray(LavaMotion.MAX_BLOBS * 2)
    private val framebuffer = IntArray(1)
    private val texture = IntArray(1)
    private val vertexArray = IntArray(1)
    private val vertexBuffer = IntArray(1)

    init {
        val quad = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val data = ByteBuffer.allocateDirect(quad.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        data.put(quad).position(0)
        glGenVertexArrays(1, vertexArray, 0)
        glBindVertexArray(vertexArray[0])
        glGenBuffers(1, vertexBuffer, 0)
        glBindBuffer(GL_ARRAY_BUFFER, vertexBuffer[0])
        glBufferData(GL_ARRAY_BUFFER, quad.size * 4, data, GL_STATIC_DRAW)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, 0)

        glGenTextures(1, texture, 0)
        glBindTexture(GL_TEXTURE_2D, texture[0])
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        glGenFramebuffers(1, framebuffer, 0)
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer[0])
        // Half floats keep the soft gradients free of banding; 8 bit is the fallback.
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA16F, width, height, 0, GL_RGBA, GL_HALF_FLOAT, null)
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture[0], 0)
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
            check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) { "No usable framebuffer" }
        }
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
    }

    private val backdrop = photo?.let { PhotoBackdrop(it, config, width, height) }
    private val black = backdrop == null && config.pureBlack
    // Without the glow behind them the shapes need some more light of their own
    private val strength = (100 - config.transparency) / 50f * when {
        !black -> 1f
        config.motion == BokehConfig.LAVA -> 2.2f
        config.motion == BokehConfig.COLLIDE -> 2.4f
        else -> 3.6f // these also fade in and out
    }
    /** How much a shape hides the photo behind it. */
    private val cover = if (backdrop == null) 0f else 0.35f + 0.5f * (strength - 1).coerceAtLeast(0f)

    fun draw(position: Float, outputFramebuffer: Int = 0) {
        glBindVertexArray(vertexArray[0])
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer[0])
        glViewport(0, 0, width, height)
        val bg = rgb(config.background)
        glClearColor(bg[0], bg[1], bg[2], 1f)
        glClear(GL_COLOR_BUFFER_BIT)
        glEnable(GL_BLEND)
        glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA) // plain adding, except that shapes dim a photo behind them a little
        val light = floatArrayOf(0.6f, 1f, 1.5f)[config.brightness]
        val c1 = rgb(config.color1)
        val c2 = rgb(config.color2)
        val turn = 2 * PI.toFloat() * position
        backdrop?.draw(turn)

        shape.use()
        glUniform1f(shape.uniform("uCover"), 0f)
        glUniform1i(shape.uniform("uShape"), 0)
        glUniform4f(shape.uniform("uAxis"), 1f, 0f, 1f, 0f)
        glUniform1f(shape.uniform("uStretch"), 1f)
        // Large, very soft light areas: the blurred background
        if (backdrop == null && !black) {
            glow(0.22f * aspect + 0.10f * cos(turn), 0.75f + 0.08f * sin(turn), 0.95f, c1, 0.26f * light)
            glow(0.80f * aspect + 0.12f * sin(turn), 0.25f + 0.08f * cos(turn), 1.00f, c2, 0.20f * light)
            glow(0.55f * aspect - 0.10f * sin(turn), 0.55f - 0.10f * cos(turn), 0.70f, mix(c1, c2, 0.5f), 0.12f * light)
        }
        glUniform1f(shape.uniform("uCover"), cover)

        if (lava != null) drawLava(lava, turn, c1, c2, light) else motion.forEach(position) { s ->
            glUniform1i(shape.uniform("uShape"), s.shape)
            glUniform4f(shape.uniform("uAxis"), cos(s.axis), sin(s.axis), cos(s.rotation), sin(s.rotation))
            glUniform1f(shape.uniform("uStretch"), s.stretch)
            quad(s.x, s.y, s.radius, s.softness, mix(c1, c2, s.mix), s.alpha * light * strength)
        }

        glDisable(GL_BLEND)
        glBindFramebuffer(GL_FRAMEBUFFER, outputFramebuffer)
        finish.use()
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, texture[0])
        glUniform1i(finish.uniform("uScene"), 0)
        glUniform1f(finish.uniform("uGrain"), grain / 255f)
        glUniform1f(finish.uniform("uBlack"), if (black) 1f else 0f)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
    }

    /** All blobs in one pass: their fields add up, which is what makes them flow into each other. */
    private fun drawLava(program: Program, turn: Float, c1: FloatArray, c2: FloatArray, light: Float) {
        var count = 0
        motion.forEach(turn / (2 * PI.toFloat())) { s ->
            blobs[count * 4] = s.x; blobs[count * 4 + 1] = s.y
            blobs[count * 4 + 2] = s.radius; blobs[count * 4 + 3] = s.stretch
            blobInfo[count * 2] = s.mix; blobInfo[count * 2 + 1] = s.softness
            count++
        }
        program.use()
        glUniform4fv(program.uniform("uBlob"), count, blobs, 0)
        glUniform2fv(program.uniform("uInfo"), count, blobInfo, 0)
        glUniform1i(program.uniform("uCount"), count)
        glUniform1f(program.uniform("uTurn"), turn)
        glUniform1f(program.uniform("uAspect"), aspect)
        glUniform1f(program.uniform("uLight"), strength * if (backdrop == null) light else light * 0.8f)
        glUniform1f(program.uniform("uCover"), cover)
        glUniform1f(program.uniform("uBlack"), if (black) 1f else 0f)
        glUniform3fv(program.uniform("uColor1"), 1, c1, 0)
        glUniform3fv(program.uniform("uColor2"), 1, c2, 0)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun glow(x: Float, y: Float, radius: Float, color: FloatArray, alpha: Float) =
        quad(x, y, radius, -1f, color, alpha)

    private fun quad(x: Float, y: Float, radius: Float, softness: Float, color: FloatArray, alpha: Float) {
        glUniform4f(shape.uniform("uRect"), x / aspect * 2 - 1, y * 2 - 1, radius * MARGIN / aspect * 2, radius * MARGIN * 2)
        glUniform1f(shape.uniform("uSoftness"), softness)
        glUniform3f(shape.uniform("uColor"), color[0] * alpha, color[1] * alpha, color[2] * alpha)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
    }

    fun release() {
        shape.delete(); finish.delete(); lava?.delete(); backdrop?.release()
        glDeleteFramebuffers(1, framebuffer, 0)
        glDeleteTextures(1, texture, 0)
        glDeleteBuffers(1, vertexBuffer, 0)
        glDeleteVertexArrays(1, vertexArray, 0)
    }

    private fun rgb(c: Int) = floatArrayOf(Color.red(c) / 255f, Color.green(c) / 255f, Color.blue(c) / 255f)
    private fun mix(a: FloatArray, b: FloatArray, t: Float) = FloatArray(3) { a[it] + (b[it] - a[it]) * t }

    internal class Program(vertex: String, fragment: String) {
        private val id = glCreateProgram()
        private val uniforms = HashMap<String, Int>()

        init {
            val shaders = listOf(GL_VERTEX_SHADER to vertex, GL_FRAGMENT_SHADER to fragment).map { (type, source) ->
                val shader = glCreateShader(type)
                glShaderSource(shader, source)
                glCompileShader(shader)
                val ok = IntArray(1)
                glGetShaderiv(shader, GL_COMPILE_STATUS, ok, 0)
                check(ok[0] != 0) { "Shader: " + glGetShaderInfoLog(shader) }
                glAttachShader(id, shader)
                shader
            }
            glLinkProgram(id)
            val ok = IntArray(1)
            glGetProgramiv(id, GL_LINK_STATUS, ok, 0)
            check(ok[0] != 0) { "Program: " + glGetProgramInfoLog(id) }
            shaders.forEach { glDeleteShader(it) }
        }

        fun use() = glUseProgram(id)
        fun uniform(name: String) = uniforms.getOrPut(name) { glGetUniformLocation(id, name) }
        fun delete() = glDeleteProgram(id)
    }

    internal companion object {
        /** Room around a shape for stretching; must match the vertex shader. */
        const val MARGIN = 1.3f

        const val SHAPE_VERTEX = """#version 300 es
layout(location = 0) in vec2 aPos;
uniform vec4 uRect;
out vec2 vPos;
void main() { vPos = aPos * 1.3; gl_Position = vec4(uRect.xy + aPos * uRect.zw, 0.0, 1.0); }"""

        const val SHAPE_FRAGMENT = """#version 300 es
precision highp float;
in vec2 vPos;
uniform float uSoftness;
uniform vec3 uColor;
uniform int uShape;
uniform vec4 uAxis;
uniform float uStretch;
uniform float uCover;
out vec4 outColor;
void main() {
    vec2 p = vec2(dot(vPos, uAxis.xy) / uStretch, dot(vPos, vec2(-uAxis.y, uAxis.x)) * uStretch);
    p = uAxis.x * p + uAxis.y * vec2(-p.y, p.x); // back to screen directions
    float d = length(p);
    if (uShape == 1) { // rounded hexagon
        vec2 h = abs(vec2(dot(p, uAxis.zw), dot(p, vec2(-uAxis.w, uAxis.z))));
        d = mix(max(h.y, h.x * 0.866 + h.y * 0.5) / 0.866, d, 0.25);
    }
    float a;
    if (uSoftness < 0.0) {
        float f = max(0.0, 1.0 - d * d);
        a = f * f;
    } else {
        a = 1.0 - smoothstep(1.0 - uSoftness, 1.0, d);
        a *= 0.75 + 0.45 * smoothstep(0.35, 1.0 - 0.5 * uSoftness, d); // brighter rim, like a real lens
        if (uShape == 2) a *= 0.12 + 1.1 * smoothstep(0.45, 0.85, d);
    }
    vec3 c = uColor * a;
    outColor = vec4(c, uCover * min(1.0, 2.0 * max(c.r, max(c.g, c.b))));
}"""

        const val FULL_VERTEX = """#version 300 es
layout(location = 0) in vec2 aPos;
out vec2 vUv;
void main() { vUv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }"""

        // A single blob of radius r has its edge where the field is 0.5625
        const val LAVA_FRAGMENT = """#version 300 es
precision highp float;
in vec2 vUv;
uniform vec4 uBlob[24];
uniform vec2 uInfo[24];
uniform int uCount;
uniform float uTurn;
uniform float uAspect;
uniform float uLight;
uniform float uCover;
uniform float uBlack;
uniform vec3 uColor1;
uniform vec3 uColor2;
out vec4 outColor;
float pool(float depth) {
    float q = clamp(0.5 - depth / 0.28, 0.0, 1.0);
    q = 1.0 - q * q;
    return q * q;
}
void main() {
    vec2 s = vec2(vUv.x * uAspect, vUv.y);
    // Slow ripples in space give the wax its uneven outline
    vec2 p = s + 0.030 * vec2(sin(s.y * 6.0 + uTurn), sin(s.x * 5.0 - uTurn))
               + 0.014 * vec2(sin(s.y * 13.0 - 2.0 * uTurn + 1.0), sin(s.x * 11.0 + 2.0 * uTurn + 2.0));
    vec2 field = vec2(0.0);
    vec2 tint = vec2(0.0);
    for (int i = 0; i < uCount; i++) {
        vec4 b = uBlob[i];
        vec2 d = (p - b.xy) * vec2(b.w, 1.0 / b.w) / (2.0 * b.z);
        float f = max(0.0, 1.0 - dot(d, d));
        f *= f;
        vec2 layer = vec2(1.0 - uInfo[i].y, uInfo[i].y);
        field += layer * f;
        tint += layer * f * uInfo[i].x;
    }
    float low = pool(0.035 + 0.025 * sin(s.x * 2.6 + uTurn) - p.y);
    float high = pool(p.y - 0.985 + 0.020 * sin(s.x * 3.1 - uTurn));
    low *= 1.0 - uBlack; high *= 1.0 - uBlack; // the pools would keep the top and bottom lit all the time
    field.x += low + high;
    tint.x += low * 0.15 + high * 0.85;
    vec2 m = tint / max(field, vec2(1e-4));

    float back = smoothstep(0.10, 1.0, field.y) * 0.16;
    float body = smoothstep(0.42, 0.72, field.x);
    float rim = body * (1.0 - smoothstep(0.55, 2.40, field.x));
    float halo = smoothstep(0.0, 0.56, field.x) * 0.07;
    back *= 1.0 - uBlack; halo *= 1.0 - uBlack; // too faint on black: they turn into dull smudges
    float front = body * (0.13 + 0.13 * (1.0 - s.y)) + rim * 0.17 + halo; // lit from below, like the lamp
    vec3 c = (mix(uColor1, uColor2, m.y) * back + mix(uColor1, uColor2, m.x) * front) * uLight;
    outColor = vec4(c, uCover * min(1.0, 2.0 * max(c.r, max(c.g, c.b))));
}"""

        const val FINISH_FRAGMENT = """#version 300 es
precision highp float;
in vec2 vUv;
uniform sampler2D uScene;
uniform float uGrain;
uniform float uBlack;
float hash(vec2 p) {
    vec3 q = fract(vec3(p.xyx) * 0.1031);
    q += dot(q, q.yzx + 33.33);
    return fract((q.x + q.y) * q.z);
}
out vec4 outColor;
void main() {
    vec3 c = texture(uScene, vUv).rgb;
    vec2 p = vUv - 0.5;
    c *= 1.0 - 0.55 * dot(p, p);
    // Fine fixed grain (triangular noise) keeps the gradients from breaking up into visible steps
    vec2 cell = floor(gl_FragCoord.xy);
    float n = hash(cell) + hash(cell + 71.7) - 1.0;
    // On black: no grain where there is no light, and no long fade through the levels just above black,
    // which many OLED panels show as blotches
    float light = max(c.r, max(c.g, c.b));
    float lit = mix(1.0, smoothstep(0.012, 0.075, light), uBlack);
    c /= mix(1.0, max(1.0, light), uBlack); // too bright: keep the color instead of turning white
    outColor = vec4(c * lit + n * uGrain * lit, 1.0);
}"""
    }
}
