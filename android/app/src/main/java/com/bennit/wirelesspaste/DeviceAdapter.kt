package com.bennit.wirelesspaste

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView

class DeviceAdapter(
    private val devices: MutableList<Device>,
    private val onRemoveClick: (Device, Int) -> Unit,
    private val onDeviceClick: (Device, Int) -> Unit
) : RecyclerView.Adapter<DeviceAdapter.DeviceViewHolder>() {

    inner class DeviceViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val statusDot: View = itemView.findViewById(R.id.statusDot)
        val deviceIcon: ImageView = itemView.findViewById(R.id.deviceIcon)
        val deviceName: TextView = itemView.findViewById(R.id.deviceName)
        val deviceAddress: TextView = itemView.findViewById(R.id.deviceAddress)
        val deviceStatus: TextView = itemView.findViewById(R.id.deviceStatus)
        val removeButton: ImageButton = itemView.findViewById(R.id.removeButton)
        val signalBar1: View = itemView.findViewById(R.id.signalBar1)
        val signalBar2: View = itemView.findViewById(R.id.signalBar2)
        val signalBar3: View = itemView.findViewById(R.id.signalBar3)
        val deviceRssi: TextView = itemView.findViewById(R.id.deviceRssi)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DeviceViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_device, parent, false)
        return DeviceViewHolder(view)
    }

    override fun onBindViewHolder(holder: DeviceViewHolder, position: Int) {
        val device = devices[position]
        val context = holder.itemView.context

        holder.deviceName.text = device.name
        holder.deviceAddress.text = device.address

        // Note: classic Bluetooth discovery has no live "connected" state,
        // so isConnected is reused here to mean "already paired".
        if (device.isConnected) {
            holder.deviceStatus.text = "Paired"
            holder.deviceStatus.setTextColor(
                context.getColor(R.color.status_connected)
            )
            holder.statusDot.setBackgroundResource(R.drawable.dot_connected)
        } else {
            holder.deviceStatus.text = "Not Paired"
            holder.deviceStatus.setTextColor(
                context.getColor(R.color.status_disconnected)
            )
            holder.statusDot.setBackgroundResource(R.drawable.dot_disconnected)
        }

        bindSignal(holder, device.rssi)

        holder.removeButton.setOnClickListener {
            onRemoveClick(device, holder.adapterPosition)
        }

        holder.itemView.setOnClickListener {
            onDeviceClick(device, holder.adapterPosition)
        }
    }

    /**
     * Renders a simple 3-bar signal strength indicator plus the raw dBm
     * value, so the strongest / closest devices are easy to spot at a
     * glance in the list.
     */
    private fun bindSignal(holder: DeviceViewHolder, rssi: Int?) {
        val context = holder.itemView.context

        holder.deviceRssi.text = if (rssi != null) "${rssi}dBm" else "—"

        // Bar thresholds (dBm): stronger (closer to 0) = more bars lit.
        val level = when {
            rssi == null -> 0
            rssi >= -60 -> 3
            rssi >= -75 -> 2
            else -> 1
        }

        val activeColor = ContextCompat.getColor(context, R.color.primary)
        val inactiveColor = ContextCompat.getColor(context, R.color.icon_muted)

        tintBar(holder.signalBar1, if (level >= 1) activeColor else inactiveColor)
        tintBar(holder.signalBar2, if (level >= 2) activeColor else inactiveColor)
        tintBar(holder.signalBar3, if (level >= 3) activeColor else inactiveColor)
    }

    private fun tintBar(bar: View, color: Int) {
        (bar.background?.mutate() as? GradientDrawable)?.setColor(color)
    }

    override fun getItemCount(): Int = devices.size

    fun removeAt(position: Int) {
        if (position < 0 || position >= devices.size) return
        devices.removeAt(position)
        notifyItemRemoved(position)
    }

    fun updateDevice(position: Int, device: Device) {
        if (position < 0 || position >= devices.size) return
        devices[position] = device
        notifyItemChanged(position)
    }

    fun submitList(newList: List<Device>) {
        devices.clear()
        devices.addAll(newList)
        notifyDataSetChanged()
    }
}
