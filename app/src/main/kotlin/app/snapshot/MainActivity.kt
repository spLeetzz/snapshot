package app.snapshot

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.content.IntentCompat
import androidx.lifecycle.ViewModelProvider
import app.snapshot.ui.SnapshotViewModel

class MainActivity : ComponentActivity() {
    private lateinit var viewModel: SnapshotViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel = ViewModelProvider(this).get(SnapshotViewModel::class.java)
        handleIntent(intent)
        setContent {
            SnapshotApp(viewModel = viewModel)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val mimeType = intent.type
        if (mimeType == null || !mimeType.startsWith("video/")) return
        val uri: Uri? = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
        if (uri != null) {
            viewModel.onSharedVideo(uri)
        }
    }
}
