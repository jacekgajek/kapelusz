@file:OptIn(ExperimentalWasmJsInterop::class)

package com.jacekgajek.kapelusz.app.e2e

import io.kotest.core.config.AbstractProjectConfig
import io.kotest.core.descriptors.Descriptor
import io.kotest.core.extensions.Extension
import io.kotest.engine.extensions.filter.DescriptorFilter
import io.kotest.engine.extensions.filter.DescriptorFilterResult
import io.kotest.engine.extensions.filter.TestPatternIncludeDescriptorFilter

/** The package of the end-to-end specs. `-Pe2e.spec` picks a spec from here only. */
private const val E2E_PACKAGE = "com.jacekgajek.kapelusz.app.e2e"

/** Kotest's settings for the browser tests. Kotest picks this class up when the tests are built. */
class BrowserTestConfig : AbstractProjectConfig() {
    override val extensions: List<Extension> = listOf(OneSpecFilter, TestsFlagFilter)
}

/** The names given with `--tests`, with `;` between them. Karma hands them over (karma.config.d/ui-tests.js). */
// language=javascript
private fun karmaIncludePattern(): JsString? = js("window.__karma__?.config?.kotestIncludePattern || null")

/** What `--tests` names: a package, a spec class, or a test in one. Empty without the flag. */
private val testsFlag: List<String> = karmaIncludePattern()?.toString().orEmpty().split(";").filter { it.isNotBlank() }

/**
 * `--tests` for the browser tests. The IDE's gutter icon runs a spec this way. Kotest has this filter built in, but
 * it reads the names from its process's environment. A browser page has none. This one reads them from Karma.
 */
private object TestsFlagFilter : TestPatternIncludeDescriptorFilter() {
    override fun filter(descriptor: Descriptor): DescriptorFilterResult = if (named(descriptor)) {
        DescriptorFilterResult.Include
    } else {
        DescriptorFilterResult.Exclude("--tests names other tests")
    }

    private fun named(descriptor: Descriptor): Boolean {
        val asked = testsFlag
        return asked.isEmpty() || asked.any { filter(it, descriptor) == DescriptorFilterResult.Include }
    }
}

/**
 * With `-Pe2e.spec` only the named end-to-end spec runs. Every other spec is skipped, the ordinary browser tests too.
 * Without the flag every spec runs.
 */
private object OneSpecFilter : DescriptorFilter {
    override fun filter(descriptor: Descriptor): DescriptorFilterResult = if (mayRun(descriptor.spec().id.value)) {
        DescriptorFilterResult.Include
    } else {
        DescriptorFilterResult.Exclude("-Pe2e.spec=$e2eSpec names another spec")
    }
}

/**
 * Whether the spec class [spec] (given with its package) may run. Without `-Pe2e.spec` every spec may. With it, only
 * the end-to-end spec that it names. Part of the name is enough.
 */
private fun mayRun(spec: String): Boolean {
    val name = spec.substringAfterLast('.')
    return e2eSpec == null || (spec.substringBeforeLast('.') == E2E_PACKAGE && name.contains(e2eSpec, ignoreCase = true))
}
