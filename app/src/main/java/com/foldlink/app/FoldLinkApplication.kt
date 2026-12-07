package com.foldlink.app

import android.app.Application
import android.util.Log
import org.conscrypt.Conscrypt
import java.security.Security

class FoldLinkApplication : Application() {

    lateinit var controller: FoldLinkController
        private set

    override fun onCreate() {
        super.onCreate()
        try {
            if (Security.getProvider("Conscrypt") == null) {
                Security.insertProviderAt(Conscrypt.newProvider(), 1)
            }
        } catch (t: Throwable) {
            Log.w("FoldLinkApp", "Conscrypt provider setup skipped: ${t.message}")
        }
        controller = FoldLinkController(applicationContext)
    }
}
