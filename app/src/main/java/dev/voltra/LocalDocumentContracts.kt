package dev.voltra

import android.content.Context
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Storage Access Framework pickers that ask for on-device locations only ([Intent.EXTRA_LOCAL_ONLY]). Backup and
 * import are meant to work offline. The flag is a request to the system picker: it hides document providers that
 * cannot serve local files, but Voltra cannot control what a provider does with a file it is given, so the
 * privacy notes describe that boundary instead of promising more.
 */
class LocalOpenDocument : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

class LocalCreateDocument(mimeType: String) : ActivityResultContracts.CreateDocument(mimeType) {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}
