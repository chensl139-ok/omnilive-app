package com.omnilive.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.omnilive.app.MainActivity
import com.omnilive.app.R

/**
 * Obsidian Glass Home Screen Widget (v5.0.0):
 * One-tap entry directly from Android Launcher into OmniLive Live Call or Safe Clear-Background.
 */
class OmniOrbWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (widgetId in appWidgetIds) {
            updateWidget(context, appWidgetManager, widgetId)
        }
    }

    companion object {
        fun updateWidget(context: Context, appWidgetManager: AppWidgetManager, widgetId: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_omnilive_orb)

            fun launchPendingIntent(action: String, reqCode: Int): PendingIntent {
                val intent = Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra(MainActivity.EXTRA_AUTO_ACTION, action)
                }
                return PendingIntent.getActivity(
                    context,
                    reqCode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }

            views.setOnClickPendingIntent(R.id.widgetRoot, launchPendingIntent(MainActivity.ACTION_START_CALL, 2001))
            views.setOnClickPendingIntent(R.id.widgetBtnCall, launchPendingIntent(MainActivity.ACTION_START_CALL, 2002))
            views.setOnClickPendingIntent(R.id.widgetBtnClean, launchPendingIntent(MainActivity.ACTION_CLEAR_BG, 2003))
            appWidgetManager.updateAppWidget(widgetId, views)
        }
    }
}
