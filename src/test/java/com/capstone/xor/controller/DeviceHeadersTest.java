package com.capstone.xor.controller;

import com.capstone.xor.util.DeviceHeaders;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 기기 헤더 해석 규칙: X-Device-Name은 UTF-8 퍼센트 인코딩을 풀고, 올바른 인코딩이 아니면 받은 그대로 둔다.
 */
class DeviceHeadersTest {

    // 클라이언트(encodeURIComponent)와 같은 꼴: 공백은 %20
    private static String encode(String name) {
        return URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
    }

    @Test
    void 퍼센트_인코딩된_한글_이름을_푼다() {
        assertEquals("보겸의 MacBook Pro", DeviceHeaders.deviceName("%EB%B3%B4%EA%B2%B8%EC%9D%98%20MacBook%20Pro"));
        assertEquals("연구실 PC (2층) #1 & 100%", DeviceHeaders.deviceName(encode("연구실 PC (2층) #1 & 100%")));
    }

    @Test
    void ASCII_이름은_그대로다() {
        assertEquals("DESKTOP-AB12CD", DeviceHeaders.deviceName("DESKTOP-AB12CD"));
        // '+'는 공백으로 바꾸지 않는다
        assertEquals("a+b", DeviceHeaders.deviceName("a+b"));
        assertEquals("a+b", DeviceHeaders.deviceName("a%2Bb"));
    }

    @Test
    void 올바른_퍼센트_인코딩이_아니면_받은_그대로_저장한다() {
        assertEquals("100%", DeviceHeaders.deviceName("100%"));           // '%' 뒤가 모자람
        assertEquals("50%zz", DeviceHeaders.deviceName("50%zz"));         // 16진수가 아님
        assertEquals("%EB%B3", DeviceHeaders.deviceName("%EB%B3"));       // 잘린 UTF-8
        assertEquals("%FF%FE", DeviceHeaders.deviceName("%FF%FE"));       // UTF-8이 아닌 바이트
        assertEquals("보겸%20PC", DeviceHeaders.deviceName("보겸%20PC")); // 인코딩 안 된 글자가 섞임
    }

    @Test
    void 비어_있으면_null이고_길면_자른다() {
        assertNull(DeviceHeaders.deviceName(null));
        assertNull(DeviceHeaders.deviceName("   "));
        assertNull(DeviceHeaders.deviceId(""));
        assertEquals(DeviceHeaders.MAX_DEVICE_NAME_LENGTH, DeviceHeaders.deviceName(encode("가".repeat(300))).length());
        assertEquals(DeviceHeaders.MAX_DEVICE_ID_LENGTH, DeviceHeaders.deviceId("x".repeat(100)).length());
        assertEquals("dev-1", DeviceHeaders.deviceId(" dev-1 "));
    }
}
