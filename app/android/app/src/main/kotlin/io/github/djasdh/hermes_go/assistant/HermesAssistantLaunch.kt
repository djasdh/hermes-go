package io.github.djasdh.hermes_go.assistant

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import io.github.djasdh.hermes_go.MainActivity

/** 只在系统助理任务中中转。Flutter 始终运行在启动器对应的普通任务中。 */
class AssistantEntryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_ASSIST
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
        })
        finish()
    }
}
