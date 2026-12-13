package io.github.zexolver.undertow

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle

/** UnifiedPush `unifiedpush://link`: tells the calling app who we are. */
class LinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.data != null && callingPackage != null) {
            val pi = PendingIntent.getBroadcast(
                this, 0, Intent("org.unifiedpush.dummy_app"), PendingIntent.FLAG_IMMUTABLE,
            )
            setResult(RESULT_OK, Intent().putExtra("pi", pi))
        } else {
            setResult(RESULT_CANCELED)
        }
        finish()
    }
}
