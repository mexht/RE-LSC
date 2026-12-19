package com.emi.tuyeasie.hass

import com.alibaba.fastjson.JSON
import com.emi.tuyeasie.data.ActivatedDevice
import com.emi.tuyeasie.data.TuyaDataPointSchema
import com.emi.tuyeasie.data.TuyaLocalProfileOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeAssistantClientTest {
    @Test
    fun convertsHttpUrlsAndAppendsWebSocketEndpoint() {
        assertEquals(
            "ws://homeassistant.local:8123/api/websocket",
            HomeAssistantProtocol.webSocketUrl("http://homeassistant.local:8123/")
        )
        assertEquals(
            "wss://example.net/hass/api/websocket",
            HomeAssistantProtocol.webSocketUrl("https://example.net/hass")
        )
    }

    @Test
    fun acceptsOnlyRfc1918IpAddresses() {
        listOf("10.0.0.1", "172.16.0.1", "172.31.255.254", "192.168.1.1").forEach { address ->
            assertTrue("Expected $address to be private", HomeAssistantProtocol.isRfc1918Address(address))
        }
        listOf("172.15.0.1", "172.32.0.1", "192.0.2.10", "256.1.1.1", "10.1.1", "not-an-ip", " ").forEach { address ->
            assertFalse("Expected $address to be rejected", HomeAssistantProtocol.isRfc1918Address(address))
        }
    }

    @Test
    fun mapsWebSocketErrorCodes() {
        assertEquals(HomeAssistantError.UNAUTHORIZED, serverError("unauthorized").error)
        assertEquals(HomeAssistantError.INVALID_FORMAT, serverError("invalid_format").error)
        assertEquals(HomeAssistantError.SERVER_ERROR, serverError("another_error").error)
        assertEquals("Connect a GitHub account to the Marketplace first.", serverError("github_not_connected", "Connect a GitHub account to the Marketplace first.").publicMessage)
    }

    @Test
    fun buildsLocalTuyaDeviceAndEntities() {
        fun dp(id: String, code: String, mode: String, schemaType: String, property: String, type: String = "obj") =
            TuyaDataPointSchema(id, code, code, mode, type, property, schemaType)
        val points = listOf(
            dp("1", "switch_led", "rw", "bool", "{}"),
            dp("2", "motion_alarm", "ro", "bool", "{}"),
            dp("3", "night_mode", "rw", "enum", """{"range":["auto","off","on"]}"""),
            dp("4", "temperature", "ro", "value", """{"min":-400,"max":800,"scale":1,"step":1,"unit":"°C"}"""),
            dp("5", "volume", "rw", "value", """{"min":0,"max":10,"step":1}"""),
            dp("6", "ptz_control", "rw", "raw", "{}", type = "raw")
        )
        val device = ActivatedDevice("dev", "key", "Garage camera", "product", "sp", null)

        val payload = HomeAssistantProtocol.localTuyaDevicePayload(device, "192.168.1.30", "2.2", points)
        assertEquals("auto", payload["protocol_version"])
        assertEquals("1,2,3,4,5,6", payload["manual_dps_strings"])
        assertEquals("3.4", HomeAssistantProtocol.localTuyaDevicePayload(device, "h", "3.4", points)["protocol_version"])

        val entities = HomeAssistantProtocol.localTuyaEntities(points)
        assertEquals(listOf("switch", "binary_sensor", "select", "sensor", "number"), entities.map { it.platform })
        assertEquals("Switch led", entities[0].fields["friendly_name"])
        assertEquals(mapOf("auto" to "auto", "off" to "off", "on" to "on"), entities[2].fields["select_options"])
        assertEquals(0.1, entities[3].fields["scaling"] as Double, 1e-9)
        assertEquals("°C", entities[3].fields["unit_of_measurement"])
        assertEquals(10.0, entities[4].fields["max_value"])
        assertFalse(entities[4].fields.containsKey("scaling"))
    }

    @Test
    fun turnsIrBlasterDataPointsIntoOneRemote() {
        fun dp(id: String, code: String, mode: String, schemaType: String, property: String = "{}") =
            TuyaDataPointSchema(id, code, code, mode, "obj", property, schemaType)
        val points = listOf(
            dp("101", "va_temperature", "ro", "value", """{"min":-200,"max":600,"scale":1,"step":1,"unit":"°C"}"""),
            dp("201", "ir_send", "rw", "string"),
            dp("202", "ir_study_code", "ro", "string")
        )

        val entities = HomeAssistantProtocol.localTuyaEntities(points)
        assertEquals(listOf("remote", "sensor"), entities.map { it.platform })
        assertEquals("201", entities[0].fields["id"])
        assertEquals("202", entities[0].fields["receive_dp"])
        assertEquals("101", entities[1].fields["id"])
    }

    @Test
    fun constructsOnvifConfigurePayload() {
        val payload = HomeAssistantProtocol.onvifConfigurePayload("Porch", "192.168.1.30", 8000, "admin", "secret")

        assertEquals(
            mapOf(
                "name" to "Porch",
                "host" to "192.168.1.30",
                "port" to 8000,
                "username" to "admin",
                "password" to "secret"
            ),
            payload
        )
    }

    @Test
    fun readsCurrentAddressFromOnvifReconfigureForm() {
        val form = JSON.parseObject(
            """
            {"type":"form","step_id":"reconfigure","errors":{},"data_schema":[
              {"name":"host","required":true,"type":"string","description":{"suggested_value":"192.168.1.30"}},
              {"name":"port","required":true,"type":"integer","description":{"suggested_value":8000}},
              {"name":"username","optional":true,"default":"","type":"string","description":{"suggested_value":"admin"}},
              {"name":"password","optional":true,"default":"","type":"string"}
            ]}
            """.trimIndent()
        )

        assertEquals("192.168.1.30" to 8000, HomeAssistantProtocol.onvifReconfigureAddress(form))
    }

    @Test
    fun readsCurrentHostFromTuyaLocalOptionsForm() {
        val form = JSON.parseObject(
            """
            {"type":"form","step_id":"user","errors":{},"data_schema":[
              {"name":"local_key","required":true,"default":"0123456789abcdef","type":"string"},
              {"name":"host","required":true,"default":"192.168.1.77","type":"string"},
              {"name":"protocol_version","required":true,"default":"3.5","type":"select","options":[["auto","auto"],["3.5","3.5"]]},
              {"name":"poll_only","required":true,"default":false,"type":"boolean"}
            ]}
            """.trimIndent()
        )

        assertEquals("192.168.1.77", HomeAssistantProtocol.tuyaLocalOptionsHost(form))
    }

    @Test
    fun readsSuggestedValuesFromGenericCameraOptionsFormIncludingSection() {
        val form = JSON.parseObject(
            """
            {"type":"form","step_id":"init","errors":{},"data_schema":[
              {"name":"stream_source","optional":true,"type":"string","description":{"suggested_value":"rtsp://admin:p@ss@192.168.1.50:554/main"}},
              {"name":"still_image_url","optional":true,"type":"string"},
              {"name":"username","optional":true,"type":"string","description":{"suggested_value":"admin"}},
              {"name":"password","optional":true,"type":"string"},
              {"name":"advanced","required":true,"type":"expandable","expanded":false,"schema":[
                {"name":"framerate","required":true,"type":"float","description":{"suggested_value":2}},
                {"name":"verify_ssl","required":true,"type":"boolean","description":{"suggested_value":true}}
              ]}
            ]}
            """.trimIndent()
        )

        assertEquals(
            mapOf(
                "stream_source" to "rtsp://admin:p@ss@192.168.1.50:554/main",
                "username" to "admin",
                "advanced" to mapOf("framerate" to 2, "verify_ssl" to true)
            ),
            HomeAssistantProtocol.suggestedValues(form)
        )
    }

    @Test
    fun replacesOnlyTheHostOfStreamUrls() {
        val url = "rtsp://admin:p@ss:w@192.168.1.50:554/main?channel=1"

        assertEquals("192.168.1.50", HomeAssistantProtocol.urlHost(url))
        assertEquals("rtsp://admin:p@ss:w@192.168.1.77:554/main?channel=1", HomeAssistantProtocol.withUrlHost(url, "192.168.1.50", "192.168.1.77"))
        assertEquals("http://192.168.1.77/snap.jpg", HomeAssistantProtocol.withUrlHost("http://192.168.1.50/snap.jpg", "192.168.1.50", "192.168.1.77"))
    }

    @Test
    fun mapsOnvifConfigureErrorsAndAbortsToMessagesWithHomeAssistantKeys() {
        val authFailed = HomeAssistantProtocol.onvifFlowFailure(
            JSON.parseObject(
                """{"type":"form","step_id":"configure","errors":{"password":"auth_failed"},""" +
                    """"description_placeholders":{"error":"Sender not Authorized"}}"""
            )
        )
        assertEquals(HomeAssistantError.SERVER_ERROR, authFailed.error)
        assertEquals(
            "Home Assistant could not log in to the ONVIF device: Sender not Authorized (auth_failed).",
            authFailed.publicMessage
        )

        val noService = HomeAssistantProtocol.onvifFlowFailure(
            JSON.parseObject("""{"type":"form","step_id":"configure","errors":{"port":"no_onvif_service"}}""")
        )
        assertTrue(noService.publicMessage.endsWith("(no_onvif_service)."))

        val unknownError = HomeAssistantProtocol.onvifFlowFailure(
            JSON.parseObject("""{"type":"form","step_id":"configure","errors":{"base":"cannot_connect"}}""")
        )
        assertEquals("Home Assistant rejected the ONVIF configuration (base: cannot_connect).", unknownError.publicMessage)

        val noH264 = HomeAssistantProtocol.onvifFlowFailure(
            JSON.parseObject("""{"type":"abort","reason":"no_h264"}""")
        )
        assertTrue(noH264.publicMessage.endsWith("(no_h264)."))

        val otherAbort = HomeAssistantProtocol.onvifFlowFailure(
            JSON.parseObject("""{"type":"abort","reason":"unique_id_mismatch"}""")
        )
        assertEquals("Home Assistant aborted the ONVIF setup (unique_id_mismatch).", otherAbort.publicMessage)
    }

    @Test
    fun buildsEntitySlugsAndNumbersTakenIds() {
        assertEquals("garage_camera_2", HomeAssistantProtocol.entitySlug("  Garage Camera #2 "))
        assertEquals("camera_do_portao", HomeAssistantProtocol.entitySlug("Câmera do Portão"))
        assertEquals("", HomeAssistantProtocol.entitySlug("摄像头"))
        assertEquals("camera.garage", HomeAssistantProtocol.freeEntityId("camera.garage", setOf("camera.other")))
        assertEquals(
            "camera.garage_3",
            HomeAssistantProtocol.freeEntityId("camera.garage", setOf("camera.garage", "camera.garage_2"))
        )
    }

    @Test
    fun picksTuyaLocalProtocolVersions() {
        val cycle = HomeAssistantProtocol.TUYA_LOCAL_PROTOCOL_CYCLE
        assertEquals(listOf("3.3", "3.5", "3.4", "3.1", "3.22", "3.42", "3.52", "3.2"), cycle)
        assertEquals(cycle, HomeAssistantProtocol.tuyaLocalVersions(null, cycle))
        assertEquals(listOf("3.3", "3.5", "3.4", "3.1"), HomeAssistantProtocol.tuyaLocalVersions(null, HomeAssistantProtocol.TUYA_LOCAL_FAST_PROTOCOLS))
        assertEquals(listOf("3.5", "3.52"), HomeAssistantProtocol.tuyaLocalVersions("3.5", cycle))
        assertEquals(listOf("3.1"), HomeAssistantProtocol.tuyaLocalVersions("3.1", cycle))
    }

    @Test
    fun parsesAndDeduplicatesTuyaLocalProfileOptions() {
        val step = JSON.parseObject(
            """
            {"type":"form","step_id":"select_type","data_schema":[
              {"name":"type","default":"smartplugv2||Brand B||Model 2","selector":{"select":{"options":[
                {"value":"smartplugv2||Brand A||Model 1","label":"Brand A Model 1 (smartplugv2)"},
                {"value":"smartplugv2||Brand B||Model 2","label":"Brand B Model 2 (smartplugv2)"},
                {"value":"simple_switch||Generic||Switch","label":"Generic Switch (simple_switch)"}
              ]}}}
            ]}
            """.trimIndent()
        )

        val options = HomeAssistantProtocol.tuyaLocalProfileOptions(step)
        assertEquals(
            listOf(
                TuyaLocalProfileOption("smartplugv2||Brand B||Model 2", "smartplugv2", "Brand B Model 2 (smartplugv2)"),
                TuyaLocalProfileOption("simple_switch||Generic||Switch", "simple_switch", "Generic Switch (simple_switch)")
            ),
            options
        )

        val plainStep = JSON.parseObject(
            """
            {"type":"form","step_id":"select_type","data_schema":[
              {"name":"type","selector":{"select":{"options":["smartplugv2","simple_switch"]}}}
            ]}
            """.trimIndent()
        )
        assertEquals(listOf("smartplugv2", "simple_switch"), HomeAssistantProtocol.tuyaLocalProfileOptions(plainStep).map { it.value })
    }

    @Test
    fun omitsNameFromOnvifConfigurePayloadWhenSchemaDropsIt() {
        val ha2026Form = JSON.parseObject(
            """
            {"type":"form","step_id":"configure","data_schema":[
              {"name":"host","required":true,"type":"string"},
              {"name":"port","required":true,"type":"integer"},
              {"name":"username","optional":true,"type":"string"},
              {"name":"password","optional":true,"type":"string"}
            ]}
            """.trimIndent()
        )
        assertEquals(
            mapOf("host" to "192.168.1.170", "port" to 5000, "username" to "admin", "password" to "secret"),
            HomeAssistantProtocol.onvifConfigurePayload(ha2026Form, "Porch", "192.168.1.170", 5000, "admin", "secret")
        )

        val legacyForm = JSON.parseObject(
            """
            {"type":"form","step_id":"configure","data_schema":[
              {"name":"name","required":true,"type":"string"},
              {"name":"host","required":true,"type":"string"},
              {"name":"port","required":true,"type":"integer"}
            ]}
            """.trimIndent()
        )
        assertEquals(
            mapOf("name" to "Porch", "host" to "192.168.1.170", "port" to 5000, "username" to "admin", "password" to "secret"),
            HomeAssistantProtocol.onvifConfigurePayload(legacyForm, "Porch", "192.168.1.170", 5000, "admin", "secret")
        )
    }
}
