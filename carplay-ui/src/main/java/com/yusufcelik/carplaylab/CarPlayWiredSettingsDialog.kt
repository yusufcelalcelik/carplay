package com.yusufcelik.carplaylab

import android.app.Activity
import android.app.AlertDialog
import android.widget.CheckBox
import android.widget.LinearLayout

/** "Kablolu CarPlay (USB)": the one switch for starting CarPlay when an iPhone is plugged into the head unit. */
object CarPlayWiredSettingsDialog {
    const val TITLE = "Kablolu CarPlay (USB)"
    const val TOGGLE = "iPhone USB'ye takılınca CarPlay'i aç"
    const val HELP = "iPhone'u USB-C → USB-A kabloyla teybin USB girişine tak. İlk bağlantıda iPhone'da “Bu bilgisayara güven”e dokun. " +
        "Teyp tek USB girişliyse Android Auto telefonu veya USB Bluetooth adaptörü aynı anda takılı olmamalıdır; CarPlay açılırken Android Auto durdurulur."

    fun show(activity: Activity) {
        val box = CheckBox(activity).apply { text = TOGGLE; isChecked = CarPlayWiredPolicy.autoOnUsb(activity) }
        val pad = (16 * activity.resources.displayMetrics.density).toInt()
        val content = LinearLayout(activity).apply { setPadding(pad, pad / 2, pad, 0); addView(box) }
        AlertDialog.Builder(activity).setTitle(TITLE).setMessage(HELP).setView(content)
            .setPositiveButton("Kaydet") { _, _ ->
                CarPlayWiredPolicy.setAutoOnUsb(activity, box.isChecked)
                CarPlayLog.i("wired: otomatik başlatma ${if (box.isChecked) "açık" else "kapalı"}")
            }.setNegativeButton("Vazgeç", null).show()
    }
}
