package com.eddboy.photorawsync

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID

internal class FujiUsbCamera(context: Context) {
    private val application = context.applicationContext
    private val manager = application.getSystemService(UsbManager::class.java)

    suspend fun requestAccess(): UsbDevice {
        val usb = manager ?: throw FujiExportException(R.string.fuji_camera_missing)
        val devices = usb.deviceList.values.filter { it.vendorId == 0x04cb && it.productId == 0x02f3 }
        val camera = devices.singleOrNull() ?: throw FujiExportException(
            if (devices.isEmpty()) R.string.fuji_camera_missing else R.string.fuji_camera_multiple
        )
        if (usb.hasPermission(camera)) return camera

        val result = CompletableDeferred<Unit>()
        val action = "${application.packageName}.FUJI_USB_PERMISSION.${UUID.randomUUID()}"
        val callback = PendingIntent.getBroadcast(
            application, 0, Intent(action).setPackage(application.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
        )
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == action) result.complete(Unit)
            }
        }
        try {
            ContextCompat.registerReceiver(application, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
            try {
                usb.requestPermission(camera, callback)
                withTimeoutOrNull(60_000) { result.await() }
                if (!usb.hasPermission(camera)) throw FujiExportException(R.string.fuji_permission_denied)
            } finally {
                application.unregisterReceiver(receiver)
            }
        } finally {
            callback.cancel()
        }
        return camera
    }

    suspend fun <T> withSession(device: UsbDevice, action: suspend (FujiPtp) -> T): T {
        val usbInterface = (0 until device.interfaceCount).asSequence().map(device::getInterface).firstOrNull {
            it.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE && it.interfaceSubclass == 1 &&
                it.interfaceProtocol == 1
        } ?: throw FujiExportException(R.string.fuji_camera_mode)
        val endpoints = (0 until usbInterface.endpointCount).map(usbInterface::getEndpoint)
            .filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
        val input = endpoints.firstOrNull { it.direction == UsbConstants.USB_DIR_IN }
            ?: throw FujiExportException(R.string.fuji_camera_mode)
        val output = endpoints.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT && it.maxPacketSize > 0 }
            ?: throw FujiExportException(R.string.fuji_camera_mode)
        val connection = manager?.openDevice(device) ?: throw FujiExportException(R.string.fuji_camera_unavailable)
        try {
            if (!connection.claimInterface(usbInterface, true)) {
                throw FujiExportException(R.string.fuji_camera_unavailable)
            }
            val job = currentCoroutineContext()
            val session = FujiPtp(UsbBulk(connection, input, output)) { job.ensureActive() }
            try {
                session.openSession()
                return action(session)
            } finally {
                // A disconnect or a cancelled data phase may make a final PTP exchange impossible.
                runCatching { session.closeSession() }
                connection.releaseInterface(usbInterface)
            }
        } finally {
            connection.close()
        }
    }

    private class UsbBulk(
        private val connection: UsbDeviceConnection,
        private val input: UsbEndpoint,
        private val output: UsbEndpoint
    ) : PtpBulkTransport {
        override val outputPacketSize get() = output.maxPacketSize

        override fun read(buffer: ByteArray): Int =
            connection.bulkTransfer(input, buffer, buffer.size, TIMEOUT_MS)

        override fun write(buffer: ByteArray, count: Int) {
            if (connection.bulkTransfer(output, buffer, count, TIMEOUT_MS) != count) {
                throw IOException("USB write to the camera failed")
            }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 5_000
    }
}
