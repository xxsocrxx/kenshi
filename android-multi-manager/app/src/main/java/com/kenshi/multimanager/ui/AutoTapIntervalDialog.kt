package com.kenshi.multimanager.ui

import android.content.Context
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.kenshi.multimanager.data.InstanceRepository
import com.kenshi.multimanager.model.InstanceConfig

object AutoTapIntervalDialog {

    fun show(
        context: Context,
        repository: InstanceRepository,
        instanceId: String,
        onUpdated: () -> Unit
    ) {
        val inst: InstanceConfig = repository.loadInstances().find { it.id == instanceId } ?: return
        val density = context.resources.displayMetrics.density
        val pad = (16 * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * density).toInt(), pad, 0)
        }

        val info = TextView(context).apply {
            text = "Tap interval in seconds (1 - 900):"
            textSize = 12f
        }
        container.addView(info)

        val etSeconds = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(inst.tapIntervalSec.toString())
            hint = "Seconds (e.g. 180)"
        }
        container.addView(etSeconds)

        val presetsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = (8 * density).toInt()
            layoutParams = lp
        }
        val presetValues = listOf(1, 3, 10, 60, 180)
        for (sec in presetValues) {
            val btn = Button(context).apply {
                text = "${sec}s"
                textSize = 11f
                setPadding(4, 0, 4, 0)
                val blp = LinearLayout.LayoutParams(0, (36 * density).toInt(), 1f)
                blp.marginEnd = (4 * density).toInt()
                layoutParams = blp
                setOnClickListener { etSeconds.setText(sec.toString()) }
            }
            presetsRow.addView(btn)
        }
        container.addView(presetsRow)

        AlertDialog.Builder(context)
            .setTitle("Tap Interval")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val sec = etSeconds.text.toString().toDoubleOrNull()?.coerceIn(0.1, 900.0) ?: (inst.tapIntervalMs / 1000.0)
                val ms = (sec * 1000.0).toLong().coerceIn(100L, 900_000L)
                repository.updateInstance(instanceId) { cur ->
                    cur.copy(tapIntervalMs = ms)
                }
                onUpdated()
                Toast.makeText(context, "Interval set to ${sec}s", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Copy to All") { _, _ ->
                val sec = etSeconds.text.toString().toDoubleOrNull()?.coerceIn(0.1, 900.0) ?: (inst.tapIntervalMs / 1000.0)
                val ms = (sec * 1000.0).toLong().coerceIn(100L, 900_000L)
                val pts = inst.tapPoints
                val all = repository.loadInstances().map { cur ->
                    cur.copy(tapIntervalMs = ms, tapPoints = pts)
                }
                repository.saveInstances(all)
                onUpdated()
                Toast.makeText(
                    context,
                    "Target & ${sec}s interval applied to ${all.size} instances",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
