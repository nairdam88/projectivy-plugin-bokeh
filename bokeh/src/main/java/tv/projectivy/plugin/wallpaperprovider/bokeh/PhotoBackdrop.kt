package tv.projectivy.plugin.wallpaperprovider.bokeh

import android.graphics.Bitmap
import android.opengl.GLES30.*
import android.opengl.GLUtils
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** The photo behind the bubbles: blurred once, then moved slowly. Every motion ends where it began. */
internal class PhotoBackdrop(photo: Bitmap, private val config: BokehConfig, width: Int, height: Int) {
    private val program = BokehScene.Program(BokehScene.FULL_VERTEX, PHOTO_FRAGMENT)
    private val textures = IntArray(3)
    private val framebuffers = IntArray(2)
    private val aspect = width.toFloat() / height
    private val gain: Float

    init {
        val tiny = Bitmap.createScaledBitmap(Bitmap.createScaledBitmap(photo, 240, 135, true), 60, 34, true)
        val pixels = IntArray(60 * 34).also { tiny.getPixels(it, 0, 60, 0, 0, 60, 34) }
        val mean = pixels.sumOf { 0.21 * (it shr 16 and 255) + 0.72 * (it shr 8 and 255) + 0.07 * (it and 255) } / pixels.size / 255
        // Every photo ends up equally dark, so icons and text stay readable
        gain = min(floatArrayOf(0.08f, 0.13f, 0.20f)[config.brightness] / mean.toFloat().coerceAtLeast(0.01f), 2.5f)

        glGenTextures(3, textures, 0)
        glBindTexture(GL_TEXTURE_2D, textures[0])
        filter(GL_LINEAR_MIPMAP_LINEAR)
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, photo, 0)
        glGenerateMipmap(GL_TEXTURE_2D)

        // Blur at a lower resolution when it is strong: same picture, far fewer samples
        val amount = config.blur / 100f
        val sigma = 0.08f * amount * amount * height
        var scale = 1
        while (sigma / scale > 6f) scale *= 2
        val w = width / scale
        val h = height / scale
        glGenFramebuffers(2, framebuffers, 0)
        val blur = BokehScene.Program(BokehScene.FULL_VERTEX, BLUR_FRAGMENT)
        blur.use()
        glDisable(GL_BLEND)
        glViewport(0, 0, w, h)
        glActiveTexture(GL_TEXTURE0)
        glUniform1i(blur.uniform("uPhoto"), 0)
        glUniform1f(blur.uniform("uSigma"), (sigma / scale).coerceAtLeast(0.01f))
        glUniform1i(blur.uniform("uRadius"), ceil(3 * sigma / scale).toInt())
        for (pass in 0..1) {
            glBindTexture(GL_TEXTURE_2D, textures[pass + 1])
            filter(GL_LINEAR)
            glBindFramebuffer(GL_FRAMEBUFFER, framebuffers[pass])
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA16F, w, h, 0, GL_RGBA, GL_HALF_FLOAT, null)
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, textures[pass + 1], 0)
            if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
            }
            glBindTexture(GL_TEXTURE_2D, textures[pass])
            glUniform2f(blur.uniform("uStep"), if (pass == 0) 1f / w else 0f, if (pass == 0) 0f else 1f / h)
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        }
        blur.delete()
    }

    private fun filter(small: Int) {
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, small)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_MIRRORED_REPEAT)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_MIRRORED_REPEAT)
    }

    fun draw(position: Float) {
        // Whole rounds only, or the loop would jump. Slower than one round means a shorter way instead.
        val turn = position * intArrayOf(1, 1, 2, 3)[config.photoSpeed]
        val way = if (config.photoSpeed == 0) 0.5f else 1f
        var zoom = 1f; var x = 0f; var y = 0f; var angle = 0f; var ripple = 0f
        when (config.photoMotion) {
            BokehConfig.DRIFT -> { zoom = 1.10f; x = 0.040f * way * cos(turn); y = 0.040f * way * sin(turn) }
            BokehConfig.ZOOM -> zoom = 1.12f - 0.11f * way * cos(turn)
            BokehConfig.PAN -> { zoom = 1.16f; x = 0.065f * way * sin(turn) }
            BokehConfig.PAN_VERTICAL -> { zoom = 1.16f; y = 0.065f * way * sin(turn) }
            BokehConfig.KEN_BURNS -> { zoom = 1.20f - 0.10f * way * cos(turn); x = 0.040f * way * cos(turn); y = -0.030f * way * cos(turn) }
            BokehConfig.SWAY -> { zoom = 1.12f; angle = 0.022f * way * sin(turn); x = 0.018f * way * sin(turn); y = 0.008f * way * cos(2 * turn) }
            BokehConfig.RIPPLE -> { zoom = 1.04f; ripple = way }
        }
        program.use()
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, textures[2])
        glUniform1i(program.uniform("uPhoto"), 0)
        glUniform4f(program.uniform("uView"), x, y, 1 / zoom, angle)
        glUniform1f(program.uniform("uAspect"), aspect)
        glUniform1f(program.uniform("uRipple"), ripple)
        glUniform1f(program.uniform("uTurn"), turn)
        glUniform1f(program.uniform("uGain"), gain)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
    }

    fun release() {
        program.delete()
        glDeleteFramebuffers(2, framebuffers, 0)
        glDeleteTextures(3, textures, 0)
    }

    private companion object {
        const val BLUR_FRAGMENT = """#version 300 es
precision highp float;
in vec2 vUv;
uniform sampler2D uPhoto;
uniform vec2 uStep;
uniform float uSigma;
uniform int uRadius;
out vec4 outColor;
void main() {
    vec3 sum = texture(uPhoto, vUv).rgb;
    float total = 1.0;
    for (int i = 1; i <= uRadius; i++) {
        float d = float(i);
        float w = exp(-d * d / (2.0 * uSigma * uSigma));
        sum += w * (texture(uPhoto, vUv + d * uStep).rgb + texture(uPhoto, vUv - d * uStep).rgb);
        total += 2.0 * w;
    }
    outColor = vec4(sum / total, 1.0);
}"""

        const val PHOTO_FRAGMENT = """#version 300 es
precision highp float;
in vec2 vUv;
uniform sampler2D uPhoto;
uniform vec4 uView;     // shift, 1 / zoom, angle
uniform float uAspect;
uniform float uRipple;
uniform float uTurn;
uniform float uGain;
out vec4 outColor;
void main() {
    vec2 p = (vUv - 0.5) * vec2(uAspect, 1.0) * uView.z;
    float s = sin(uView.w), c = cos(uView.w);
    p = vec2(p.x * c - p.y * s, p.x * s + p.y * c);
    p += uRipple * (0.0060 * vec2(sin(p.y * 9.0 + uTurn * 2.0), sin(p.x * 7.0 - uTurn * 2.0))
                  + 0.0025 * vec2(sin(p.y * 23.0 - uTurn * 3.0), sin(p.x * 19.0 + uTurn * 3.0)));
    vec2 uv = p / vec2(uAspect, 1.0) + 0.5 + uView.xy;
    vec3 rgb = texture(uPhoto, vec2(uv.x, 1.0 - uv.y)).rgb; // bitmaps start at the top
    rgb = max(mix(vec3(dot(rgb, vec3(0.21, 0.72, 0.07))), rgb, 1.25), 0.0) * uGain;
    outColor = vec4(rgb / (1.0 + max(rgb - 0.3, 0.0) * 1.5), 1.0);
}"""
    }
}
