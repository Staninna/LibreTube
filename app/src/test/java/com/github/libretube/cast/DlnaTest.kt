package com.github.libretube.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaTest {
    @Test
    fun formatsAndParsesTimes() {
        assertEquals("0:00:00", DlnaPlayer.formatTime(0))
        assertEquals("1:02:03", DlnaPlayer.formatTime(3_723_000))
        assertEquals(3_723_000L, DlnaPlayer.parseTime("1:02:03"))
        assertEquals(3_723_500L, DlnaPlayer.parseTime("01:02:03.500"))
        assertNull(DlnaPlayer.parseTime("NOT_IMPLEMENTED"))
        assertNull(DlnaPlayer.parseTime(null))
    }

    @Test
    fun metadataIsEscaped() {
        val didl = DlnaPlayer.didl(
            RemoteMedia("http://10.0.0.2:5000/a/b.mp4", "Tom & Jerry <live>", "\"Uploader\"", null, 61_000, 1234)
        )
        assertTrue(didl.contains("<dc:title>Tom &amp; Jerry &lt;live&gt;</dc:title>"))
        assertTrue(didl.contains("size=\"1234\" duration=\"0:01:01.000\""))
        // the whole document goes into another XML document, so it is valid XML itself
        DlnaPlayer.parse(didl.toByteArray())
    }

    @Test
    fun readsTheRendererFromADeviceDescription() {
        val xml = """
            <?xml version="1.0"?>
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <device>
                <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
                <friendlyName>Living room TV</friendlyName>
                <UDN>uuid:1234</UDN>
                <serviceList>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                    <controlURL>/upnp/control/RenderingControl1</controlURL>
                  </service>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                    <controlURL>upnp/control/AVTransport1</controlURL>
                  </service>
                </serviceList>
              </device>
            </root>
        """.trimIndent().toByteArray()
        val device = CastDiscovery.parseDescription("http://192.168.1.20:9197/dmr/desc.xml", xml)!!
        assertEquals("Living room TV", device.name)
        assertEquals("dlna:uuid:1234", device.id)
        assertEquals("http://192.168.1.20:9197/dmr/upnp/control/AVTransport1", device.avTransportUrl)
        assertEquals("urn:schemas-upnp-org:service:AVTransport:1", device.avTransportType)
        assertEquals("http://192.168.1.20:9197/upnp/control/RenderingControl1", device.renderingControlUrl)
    }

    @Test
    fun skipsDevicesWithoutAvTransport() {
        val xml = """
            <root xmlns="urn:schemas-upnp-org:device-1-0"><device>
              <friendlyName>Router</friendlyName>
              <serviceList><service><serviceType>urn:schemas-upnp-org:service:WANIPConnection:1</serviceType>
              <controlURL>/ctl</controlURL></service></serviceList>
            </device></root>
        """.trimIndent().toByteArray()
        assertNull(CastDiscovery.parseDescription("http://192.168.1.1/desc.xml", xml))
    }
}
