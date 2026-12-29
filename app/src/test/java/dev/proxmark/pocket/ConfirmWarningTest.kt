package dev.proxmark.pocket

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.proxmark.pocket.tools.T55XX_CHK_WARNING
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.ToolCatalog
import dev.proxmark.pocket.tools.WorkflowContext
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The T55xx password check is confirmed with its own risk, not as a write. */
@RunWith(RobolectricTestRunner::class)
class ConfirmWarningTest {
    private val ui = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(ComposeHost()).around(ui)

    private fun passwordCheck() = TagWorkflowEngine.ingest(
        WorkflowContext(), "lf t55xx detect",
        File("src/test/resources/pm3/lf/t55xx-detect-fsk.txt").readText()
            .replace("Password set...... No", "Password set...... Yes")
    ).nextSteps().first { it.id == "t55_chk_pwd" }

    @Test fun theStepAndTheToolCarryTheWarning() {
        assertEquals(T55XX_CHK_WARNING, passwordCheck().warning)
        assertEquals(T55XX_CHK_WARNING, ToolCatalog.tools.first { it.id == "lf_t55xx_chk" }.warning)
    }

    @Test fun theDialogNamesTheRiskInsteadOfAWrite() {
        val step = passwordCheck()
        val model = PocketModel(ApplicationProvider.getApplicationContext<Application>())
        ui.setContent {
            ConfirmWriteDialog(PendingWrite(step.title, step.command, guidedStep = step), model) {}
        }
        ui.onNodeWithText(T55XX_CHK_WARNING).assertExists()
        ui.onNodeWithText("writes or erases", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Run").assertExists()
    }
}
