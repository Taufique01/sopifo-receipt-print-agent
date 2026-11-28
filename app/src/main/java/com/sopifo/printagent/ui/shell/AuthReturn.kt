package com.sopifo.printagent.ui.shell

import kotlinx.coroutines.flow.MutableStateFlow

/** sopifo://auth?code=… from the Facebook Chrome tab, waiting for the web view to consume it. */
object AuthReturn {
    val code = MutableStateFlow<String?>(null)
}

/** A file shared to the app (Share → Sopifo): opens Quick print with it. */
object SharedFile {
    /** [sourceApp]: the app it was shared from (Android's referrer), for the print records (2.1.26). */
    data class Item(val uri: android.net.Uri, val isPdf: Boolean, val sourceApp: String? = null)
    val item = MutableStateFlow<Item?>(null)
}
