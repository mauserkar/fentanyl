package com.fentanyl

import android.app.Application
import com.fentanyl.security.CryptoProviders

class fentanylApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        // Point user.home at app-private storage before MINA SSHD probes filesystem defaults.
        System.setProperty("user.home", filesDir.absolutePath)
        CryptoProviders.ensureRegistered()
        container = AppContainer(applicationContext)
    }
}
