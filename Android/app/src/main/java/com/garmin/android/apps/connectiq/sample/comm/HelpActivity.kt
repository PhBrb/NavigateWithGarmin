package com.garmin.android.apps.connectiq.sample.comm

import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/** Explains the watch app. If its controls change, change the texts here and in README.md. */
class HelpActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_help)
        val list = findViewById<LinearLayout>(R.id.help_list)
        val texts = resources.getTextArray(R.array.help_texts)    // keeps bold text
        for ((i, topic) in resources.getStringArray(R.array.help_topics).withIndex()) {
            val row = layoutInflater.inflate(R.layout.row_help, list, false)
            row.findViewById<TextView>(R.id.help_topic).text = topic
            row.findViewById<TextView>(R.id.help_text).text = texts[i]
            list.addView(row)
        }
    }
}
