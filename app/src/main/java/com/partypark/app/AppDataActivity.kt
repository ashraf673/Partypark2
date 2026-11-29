package com.partypark.app

import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.util.Locale

class AppDataActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_app_data)
        val queued = PhotoBackupStore(applicationContext).all()
        val totalBytes = queued.sumOf { photo ->
            val file = File(photo.path)
            if (file.isFile) file.length() else 0L
        }
        findViewById<TextView>(R.id.queued_photo_count).text =
            "${queued.size} ${if (queued.size == 1) "photo" else "photos"} in queue"
        findViewById<TextView>(R.id.queued_photo_size).text =
            "Total size: ${formatBytes(totalBytes)}"
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB")
        var value = bytes.toDouble()
        var unit = -1
        do { value /= 1024.0; unit++ } while (value >= 1024.0 && unit < units.lastIndex)
        return String.format(Locale.getDefault(), "%.2f %s", value, units[unit])
    }
}