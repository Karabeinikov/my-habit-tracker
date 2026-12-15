package com.example.habittracker

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import java.time.LocalDate

class HabitWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        updateAllWidgets(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH) {
            updateAllWidgets(context)
        }
    }

    companion object {
        const val ACTION_REFRESH = "com.example.habittracker.WIDGET_REFRESH"

        fun updateAllWidgets(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, HabitWidgetProvider::class.java))
            if (ids.isEmpty()) return

            val repo = HabitRepository(context)
            val habits = repo.loadHabits()
            val now = LocalDate.now()
            val monthName = monthNameGenWidget(now.monthValue)

            val sb = StringBuilder()
            if (habits.isEmpty()) {
                sb.append("Нет задач")
            } else {
                habits.take(4).forEach { h ->
                    val done = h.isDoneIn(now.year, now.monthValue)
                    sb.append(if (done) "✅ " else "⬜ ")
                    sb.append(h.name)
                    if (done) {
                        val d = h.completedDateIn(now.year, now.monthValue)?.dayOfMonth
                        if (d != null) sb.append(" (${d} $monthName)")
                    }
                    sb.append("\n")
                }
                if (habits.size > 4) sb.append("...и ещё ${habits.size - 4}")
            }

            ids.forEach { id ->
                val views = RemoteViews(context.packageName, R.layout.widget_layout)
                views.setTextViewText(R.id.widget_content, sb.toString().trim())

                val refreshIntent = Intent(context, HabitWidgetProvider::class.java).apply {
                    action = ACTION_REFRESH
                }
                val pi = PendingIntent.getBroadcast(
                    context, 0, refreshIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                views.setOnClickPendingIntent(R.id.widget_refresh, pi)

                // Тап по виджету открывает приложение
                val openIntent = Intent(context, MainActivity::class.java)
                val openPi = PendingIntent.getActivity(
                    context, 1, openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                views.setOnClickPendingIntent(R.id.widget_title, openPi)

                manager.updateAppWidget(id, views)
            }
        }

        private fun monthNameGenWidget(m: Int) = listOf(
            "янв","фев","мар","апр","май","июн","июл","авг","сен","окт","ноя","дек"
        )[m - 1]
    }
}
