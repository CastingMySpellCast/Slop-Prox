package dev.proxmark.pocket.screens

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.proxmark.pocket.AppScope
import dev.proxmark.pocket.SavedTagWalletSection
import dev.proxmark.pocket.ui.*

/** The saved tag wallet. The shell lists dumps, keys and history beneath it. */
@Composable
fun CardsScreen(app: AppScope) {
    val model = app.model
    val wallet = model.visibleSavedTags
    Body {
        if (model.demo) DemoNotice()
        SectionTitle("Saved Wallet (${wallet.size})")
        if (wallet.isEmpty()) {
            Text("No saved cards yet", style = typography.titleMedium)
            Note("Scan any HF or LF tag on Home and tap Save to Wallet to clone or emulate it later.")
            Spacer(Modifier.height(Space.gap))
            // without a reader there is nothing to scan with, so the next step is to connect one
            if (model.connected) Action("Scan a tag", quiet = true) { model.startGuidedScan("auto") }
            else ConnectActions(app)
        } else SavedTagWalletSection(
            tags = wallet,
            onLoad = model::loadSavedTagIntoWorkflow,
            onDelete = model::deleteSavedTag,
            showHeading = false
        )
    }
}
