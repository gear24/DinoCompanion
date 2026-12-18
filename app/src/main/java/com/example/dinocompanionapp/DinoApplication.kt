package com.example.dinocompanionapp

import android.app.Application
import com.example.dinocompanionapp.data.DinoRuntime

class DinoApplication : Application() {

    lateinit var runtime: DinoRuntime
        private set

    override fun onCreate() {
        super.onCreate()
        runtime = DinoRuntime(this)
    }
}