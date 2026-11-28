package cn.devcxl.photosync.editor.render

import java.io.File

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: the uniform bindings of [EffectsOutputGlProgram] against the declarations of
 * [EffectsOutputShaderSources].
 *
 * GLSL ES rejects a setter whose component count differs from the declaration: `glUniform3f` loading
 * a `vec4` generates `GL_INVALID_OPERATION` and leaves the uniform at its zero value, while desktop
 * GL accepts it. A strict driver therefore fails the Pass D draw (Mali aborts the 24 MP cut-out bake
 * with `0x502` on the following `glReadPixels`), and a lenient one silently composites the solid
 * backdrop against black. The contract is locked here on the JVM instead of on a device.
 *
 * The check reads the binder, its location table and the shader source, so a new Pass D uniform
 * cannot ship with a mismatched setter.
 */
class PassDUniformBindingContractTest {

    @Test
    fun shouldMatchTheDeclaredType_whenThePassDBinderLoadsEveryUniform() {
        val declarations = shaderDeclarations()
        val bindings = binderBindings()

        assertFalse("The Pass D binder must load uniforms", bindings.isEmpty())
        assertTrue("The subject colour binding must be covered", bindings.containsKey(SUBJECT_COLOR))
        for ((uniformName, call) in bindings) {
            val declared = declarations[uniformName]
                ?: throw AssertionError(
                    "$uniformName is loaded by $call but the Pass D shader does not declare it"
                )
            assertTrue("$call cannot load $uniformName declared as $declared", call.accepts(declared))
        }
    }

    private fun shaderDeclarations(): Map<String, String> {
        // Pass D links the shared Pass B vertex stage, so its uScale/uOffset belong to the program too.
        val sources = EffectsOutputShaderSources.FRAGMENT_SHADER_ES3 + "\n" +
            ExposureShaderSources.VERTEX_SHADER_ES3
        return DECLARATION.findAll(sources)
            .associate { match -> match.groupValues[UNIFORM_NAME] to match.groupValues[UNIFORM_TYPE] }
    }

    private fun binderBindings(): Map<String, UniformCall> {
        val binder = stripComments(File(BINDER_PATH).readText())
        val locations = locationNames()
        return CALL.findAll(binder).mapNotNull { match ->
            val call = UniformCall.of(match.value) ?: return@mapNotNull null
            val argument = firstArgumentAt(binder, binder.indexOf('(', match.range.last + 1))
            val location = LOCATION_ARGUMENT.matchEntire(argument) ?: return@mapNotNull null
            val uniformName = locations[location.groupValues[1]] ?: return@mapNotNull null
            uniformName to call
        }.toMap()
    }

    private fun locationNames(): Map<String, String> =
        LOCATION.findAll(File(LOCATIONS_PATH).readText())
            .associate { match -> match.groupValues[1] to match.groupValues[2] }

    /** Reads the first argument of the call whose `(` sits at [openParen]. */
    private fun firstArgumentAt(source: String, openParen: Int): String {
        if (openParen < 0) return ""
        val end = source.indexOfAny(charArrayOf(',', ')'), openParen + 1)
        if (end < 0) return ""
        return source.substring(openParen + 1, end).trim()
    }

    private fun stripComments(source: String): String =
        source.replace(BLOCK_COMMENT, " ").replace(LINE_COMMENT, " ")

    private companion object {
        const val SUBJECT_COLOR = "uSubjectColor"

        const val BINDER_PATH =
            "src/main/java/cn/devcxl/photosync/editor/render/EffectsOutputGlProgram.kt"
        const val LOCATIONS_PATH =
            "src/main/java/cn/devcxl/photosync/editor/render/EffectsOutputUniformLocations.kt"

        const val UNIFORM_NAME = 2
        const val UNIFORM_TYPE = 1

        val DECLARATION = Regex(
            "uniform\\s+(?:highp\\s+|mediump\\s+|lowp\\s+)?" +
                "(sampler2D|sampler3D|float|vec2|vec3|vec4|ivec2|ivec3|ivec4|int|mat2|mat3|mat4)" +
                "\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(?:\\[\\s*\\d+\\s*])?\\s*;"
        )
        val CALL = Regex("glUniform\\w+")
        val LOCATION_ARGUMENT = Regex("uniforms\\.(\\w+Loc)")
        val LOCATION = Regex("(\\w+Loc)\\s*=\\s*GLES20\\.glGetUniformLocation\\(programId,\\s*\"(\\w+)\"\\)")
        val BLOCK_COMMENT = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
        val LINE_COMMENT = Regex("//[^\n]*")
    }
}

/**
 * Value domain a `glUniform*` entry point's suffix implies.
 */
private enum class UniformDomain { FLOAT, INT, MATRIX }

/**
 * Component count and value domain one `glUniform*` call writes.
 *
 * @property function The GL entry point the binder calls, used in assertion messages.
 * @property components Number of components the call supplies.
 * @property domain Value domain implied by the entry point's suffix.
 */
private class UniformCall(
    private val function: String,
    private val components: Int,
    private val domain: UniformDomain
) {

    /** True when [declared], the GLSL type of the uniform, is loadable through this call. */
    fun accepts(declared: String): Boolean = when {
        declared.startsWith("sampler") -> domain == UniformDomain.INT && components == 1
        domain == UniformDomain.MATRIX -> declared == "mat$components"
        domain == UniformDomain.INT -> declared == if (components == 1) "int" else "ivec$components"
        else -> declared == if (components == 1) "float" else "vec$components"
    }

    override fun toString(): String = function

    companion object {

        /** Parses `glUniform3f`-style names; `null` for entry points the Pass D binder never uses. */
        fun of(function: String): UniformCall? {
            val suffix = function.removePrefix("glUniform")
            if (suffix.startsWith("Matrix")) {
                val size = suffix.getOrNull("Matrix".length)?.digitToIntOrNull() ?: return null
                return UniformCall(function, size, UniformDomain.MATRIX)
            }
            val size = suffix.firstOrNull()?.digitToIntOrNull() ?: return null
            val form = suffix.drop(1)
            val domain = when {
                form.startsWith("u") -> return null
                form.startsWith("f") -> UniformDomain.FLOAT
                form.startsWith("i") -> UniformDomain.INT
                else -> return null
            }
            return UniformCall(function, size, domain)
        }
    }
}
