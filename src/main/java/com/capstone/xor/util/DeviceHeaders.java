package com.capstone.xor.util;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * 기기 헤더(X-Device-Id, X-Device-Name) 해석 (docs/design.md 2.5 기기와 폴더 위치).
 *
 * HTTP 헤더에는 ASCII만 안전하게 실을 수 있으므로, 클라이언트는 기기 이름(호스트명)을
 * UTF-8 퍼센트 인코딩(encodeURIComponent)해서 보내고 서버가 풀어서 저장한다.
 * 올바른 퍼센트 인코딩이 아닌 값은 받은 그대로 저장한다.
 */
public final class DeviceHeaders {

    public static final int MAX_DEVICE_ID_LENGTH = 64;
    public static final int MAX_DEVICE_NAME_LENGTH = 255;

    private DeviceHeaders() {
    }

    // X-Device-Id: 비어 있으면 null, 길면 컬럼 길이에 맞춰 자른다
    public static String deviceId(String header) {
        return truncate(header, MAX_DEVICE_ID_LENGTH);
    }

    // X-Device-Name: 퍼센트 인코딩을 풀고(실패하면 그대로) 컬럼 길이에 맞춰 자른다
    public static String deviceName(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        return truncate(decodePercentUtf8(header.trim()), MAX_DEVICE_NAME_LENGTH);
    }

    /**
     * UTF-8 퍼센트 인코딩을 엄격하게 푼다.
     * '%' 뒤가 16진수 두 자리가 아니거나, ASCII가 아닌 글자가 섞였거나, 풀어낸 바이트가 올바른 UTF-8이 아니면
     * 받은 값을 그대로 돌려준다. '+'는 공백으로 바꾸지 않는다(encodeURIComponent 기준).
     */
    static String decodePercentUtf8(String value) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%') {
                if (i + 2 >= value.length()) {
                    return value;
                }
                int high = Character.digit(value.charAt(i + 1), 16);
                int low = Character.digit(value.charAt(i + 2), 16);
                if (high < 0 || low < 0) {
                    return value;
                }
                bytes.write((high << 4) | low);
                i += 2;
            } else if (c < 0x80) {
                bytes.write(c);
            } else {
                return value;
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes.toByteArray()))
                    .toString();
        } catch (CharacterCodingException e) {
            return value;
        }
    }

    private static String truncate(String value, int maxLength) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() > maxLength ? trimmed.substring(0, maxLength) : trimmed;
    }
}
