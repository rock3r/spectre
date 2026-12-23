package dev.sebastiano.spectre.testing.contract

import dev.sebastiano.spectre.core.app.AppSessionErrorCode
import dev.sebastiano.spectre.core.app.AppSessionException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FakeAppSessionDriverContractTest {

    @Test
    fun `contract corpus passes against the fake app-session driver`() {
        FakeAppSessionDriver().use { driver ->
            val result = AutomatorContractCorpus.run(driver)

            assertEquals(AutomatorTransport.App, result.transport)
            result.requireAllPassed()
            assertTrue(result.results.any { it.id == "windows-round-trip" && it.passed })
            assertTrue(result.results.any { it.id == "all-nodes-round-trip" && it.passed })
            assertTrue(result.results.any { it.id == "click-unknown-key-fails" && it.passed })
        }
    }

    @Test
    fun `fake driver exposes the accesskit fixture tree shape`() {
        FakeAppSessionDriver().use { driver ->
            assertEquals(
                listOf(ContractWindow(surfaceId = "w0", title = "Spectre AccessKit Fixture")),
                driver.windows(),
            )
            val nodes = driver.allNodes()
            assertTrue(nodes.any { it.text == "Save changes" })
            assertTrue(nodes.any { it.text == "Receive updates" })
            assertTrue(nodes.any { it.text == "Account name" })
            assertTrue(nodes.any { it.text == "Unavailable action" })
            assertTrue(nodes.any { it.text == "Scrolled away" })
            assertTrue(nodes.any { it.text == "Details" })
            assertTrue(nodes.none { it.key.isBlank() })
            assertEquals(nodes.size, nodes.map { it.key }.toSet().size)
        }
    }

    @Test
    fun `fake driver serves text and role selectors over the fixture tree`() {
        FakeAppSessionDriver().use { driver ->
            assertEquals(
                listOf("Save changes"),
                driver.findByText("Save changes", exact = true).mapNotNull { it.text },
            )
            assertTrue(driver.findByText("changes", exact = false).isNotEmpty())
            assertEquals(
                setOf(
                    "Save changes",
                    "Open details",
                    "Unavailable action",
                    "Scrolled away",
                ),
                driver.findByRole("button").mapNotNull { it.text }.toSet(),
            )
            assertTrue(driver.findByRole("not-a-role").isEmpty())
            assertTrue(driver.findByTestTag(ContractFixtureTags.BUTTON).isEmpty())
            assertTrue(driver.findByContentDescription("no-such-description-xyz").isEmpty())
        }
    }

    @Test
    fun `fake driver rejects pointer and typing input as unsupported for app sessions`() {
        FakeAppSessionDriver().use { driver ->
            val click = assertFailsWith<AppSessionException> { driver.click("w0/primary-button") }
            assertEquals(AppSessionErrorCode.UnsupportedForSession, click.code)

            val type = assertFailsWith<AppSessionException> { driver.typeText("hello") }
            assertEquals(AppSessionErrorCode.UnsupportedForSession, type.code)
        }
    }
}
