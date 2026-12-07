package com.estacionamiento.app

import android.app.Application

class EstacionamientoApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
