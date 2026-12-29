package dev.proxmark.pocket

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.os.Parcelable
import java.lang.reflect.Proxy
import org.robolectric.shadows.ShadowUsbDeviceConnection

// the framework has no public way to make a UsbDevice
internal fun usbDevice(
    id: Int,
    vendor: Int,
    product: Int,
    deviceClass: Int = 0,
    interfaces: Int = 1,
    interfaceClass: Int = UsbConstants.USB_CLASS_VENDOR_SPEC,
    productName: String? = null
): UsbDevice {
    val int = Int::class.javaPrimitiveType!!
    val parcelables = emptyArray<Parcelable>().javaClass
    fun construct(name: String, vararg values: Any?): Parcelable {
        val type = Class.forName("android.hardware.usb.$name")
        val constructor = type.declaredConstructors.first { it.parameterTypes.size == values.size }
        constructor.isAccessible = true
        return constructor.newInstance(*values) as Parcelable
    }
    fun endpoint(address: Int) = android.hardware.usb.UsbEndpoint::class.java
        .getDeclaredConstructor(int, int, int, int)
        .newInstance(address, UsbConstants.USB_ENDPOINT_XFER_BULK, 64, 0)
    val list = Array<Parcelable>(interfaces) { index ->
        construct("UsbInterface", index, 0, null, interfaceClass, 0, 0).also {
            val endpoints = arrayOf<Parcelable>(endpoint(0x81 + index), endpoint(0x02 + index))
            it.javaClass.getMethod("setEndpoints", parcelables).invoke(it, endpoints)
        }
    }
    val configuration = construct("UsbConfiguration", 1, null, 0x80, 50)
    configuration.javaClass.getMethod("setInterfaces", parcelables).invoke(configuration, list)
    val configurations = java.lang.reflect.Array.newInstance(configuration.javaClass, 1)
    java.lang.reflect.Array.set(configurations, 0, configuration)

    val builderType = Class.forName("android.hardware.usb.UsbDevice\$Builder")
    val builder = builderType.declaredConstructors.first { it.parameterTypes.size == 16 }.newInstance(
        "/dev/bus/usb/001/%03d".format(id), vendor, product, deviceClass, 0, 0, null, productName, "1.00",
        configurations, null, false, false, false, false, false
    )
    val readerType = Class.forName("android.hardware.usb.IUsbSerialReader")
    val reader = Proxy.newProxyInstance(readerType.classLoader, arrayOf(readerType)) { _, _, _ -> null }
    return builderType.getMethod("build", readerType).invoke(builder, reader) as UsbDevice
}
