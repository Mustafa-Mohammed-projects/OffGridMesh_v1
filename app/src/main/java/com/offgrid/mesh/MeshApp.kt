package com.offgrid.mesh

import android.app.Application

class MeshApp : Application() {
    lateinit var controller: MeshController
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        controller = MeshController(this)
    }

    companion object {
        lateinit var instance: MeshApp
            private set
    }
}
