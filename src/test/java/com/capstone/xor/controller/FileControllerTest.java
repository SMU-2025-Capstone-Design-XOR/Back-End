package com.capstone.xor.controller;

import com.capstone.xor.dto.ChangesResponse;
import com.capstone.xor.dto.FileChange;
import com.capstone.xor.entity.FileMeta;
import com.capstone.xor.exception.ConflictException;
import com.capstone.xor.security.JwtUtil;
import com.capstone.xor.service.FileService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 동기화 API의 HTTP 모양 테스트: 변경 목록, 삭제(409 본문), 최신본 다운로드 헤더, 소유자 확인.
 */
@WebMvcTest(FileController.class)
class FileControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private FileService fileService;

    @MockitoBean
    private JwtUtil jwtUtil;

    @TestConfiguration
    static class TestConfig {
        @Bean
        public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
            http.csrf(csrf -> csrf.disable())
                    .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
            return http.build();
        }
    }

    // JwtAuthenticationFilter가 만드는 것과 같은 모양의 인증 정보 (details = 사용자 id)
    private static Authentication authOf(long userId) {
        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                "testuser", null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        auth.setDetails(userId);
        return auth;
    }

    private static FileChange change(String relativePath, int version, boolean deleted, long changeSeq) {
        FileMeta fileMeta = new FileMeta();
        fileMeta.setId(7L);
        fileMeta.setRelativePath(relativePath);
        fileMeta.setCurrentVersion(version);
        fileMeta.setHash("ab".repeat(32));
        fileMeta.setSize(12L);
        fileMeta.setDeleted(deleted);
        fileMeta.setChangeSeq(changeSeq);
        fileMeta.setLastDeviceId("dev-a");
        return new FileChange(fileMeta);
    }

    @Test
    void 변경_목록은_cursor와_FileChange_배열을_돌려준다() throws Exception {
        when(fileService.getChanges(1L, 10L, 3L)).thenReturn(new ChangesResponse(5,
                List.of(change("docs/a.txt", 2, false, 4), change("b.txt", 1, true, 5))));

        mockMvc.perform(get("/users/1/sync-folders/10/changes").param("since", "3")
                        .with(authentication(authOf(1L))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cursor").value(5))
                .andExpect(jsonPath("$.changes.length()").value(2))
                .andExpect(jsonPath("$.changes[0].fileId").value(7))
                .andExpect(jsonPath("$.changes[0].relativePath").value("docs/a.txt"))
                .andExpect(jsonPath("$.changes[0].version").value(2))
                .andExpect(jsonPath("$.changes[0].hash").value("ab".repeat(32)))
                .andExpect(jsonPath("$.changes[0].size").value(12))
                .andExpect(jsonPath("$.changes[0].deleted").value(false))
                .andExpect(jsonPath("$.changes[0].deviceId").value("dev-a"))
                .andExpect(jsonPath("$.changes[0].changeSeq").value(4))
                .andExpect(jsonPath("$.changes[0].lastModified").isString())
                .andExpect(jsonPath("$.changes[1].deleted").value(true));
    }

    @Test
    void since를_생략하면_0이다() throws Exception {
        when(fileService.getChanges(1L, 10L, 0L)).thenReturn(new ChangesResponse(0, List.of()));

        mockMvc.perform(get("/users/1/sync-folders/10/changes").with(authentication(authOf(1L))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cursor").value(0))
                .andExpect(jsonPath("$.changes.length()").value(0));
    }

    @Test
    void 삭제는_changeSeq를_돌려주고_기기_헤더를_넘긴다() throws Exception {
        when(fileService.deleteFile(1L, 10L, 7L, 3, "dev-b")).thenReturn(9L);

        mockMvc.perform(delete("/users/1/sync-folders/10/files/7").param("baseVersion", "3")
                        .header("X-Device-Id", "dev-b")
                        .with(authentication(authOf(1L))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.changeSeq").value(9));
    }

    @Test
    void 삭제_충돌은_409와_현재_상태를_돌려준다() throws Exception {
        when(fileService.deleteFile(anyLong(), anyLong(), anyLong(), any(), any()))
                .thenThrow(new ConflictException("서버의 현재 버전이 다릅니다.", change("a.txt", 4, false, 8)));

        mockMvc.perform(delete("/users/1/sync-folders/10/files/7").param("baseVersion", "3")
                        .with(authentication(authOf(1L))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.current.version").value(4))
                .andExpect(jsonPath("$.current.relativePath").value("a.txt"))
                .andExpect(jsonPath("$.current.deleted").value(false));
    }

    @Test
    void 최신본_다운로드는_경로를_그대로_넘기고_버전과_해시_헤더를_싣는다() throws Exception {
        // 이름에 '+'와 '%'가 있어도 한 번만 디코딩된 값이 서비스로 간다
        String path = "보고서 모음/a+b %20 #1 & c.txt";
        byte[] body = "본문".getBytes(StandardCharsets.UTF_8);
        when(fileService.downloadLatest(1L, 10L, path)).thenReturn(new FileService.LatestFile(
                "a+b %20 #1 & c.txt", 3, "cd".repeat(32), body.length, new ByteArrayResource(body)));

        mockMvc.perform(get("/users/1/sync-folders/10/files/download").param("path", path)
                        .with(authentication(authOf(1L))))
                .andExpect(status().isOk())
                .andExpect(header().string("X-File-Version", "3"))
                .andExpect(header().string("X-File-Hash", "cd".repeat(32)))
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"a%2Bb%20%2520%20%231%20%26%20c.txt\"; "
                                + "filename*=UTF-8''a%2Bb%20%2520%20%231%20%26%20c.txt"))
                .andExpect(header().longValue("Content-Length", body.length))
                .andExpect(content().bytes(body));
    }

    @Test
    void 다른_사용자의_경로는_403이고_서비스를_부르지_않는다() throws Exception {
        mockMvc.perform(get("/users/2/sync-folders/10/changes").with(authentication(authOf(1L))))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/users/2/sync-folders/10/files/7").with(authentication(authOf(1L))))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/users/2/sync-folders/10/files/download").param("path", "a.txt")
                        .with(authentication(authOf(1L))))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/users/2/sync-folders/10/files/meta").param("path", "a.txt")
                        .with(authentication(authOf(1L))))
                .andExpect(status().isForbidden());

        verify(fileService, never()).getChanges(anyLong(), anyLong(), anyLong());
        verify(fileService, never()).deleteFile(anyLong(), anyLong(), anyLong(), any(), any());
        verify(fileService, never()).downloadLatest(anyLong(), anyLong(), anyString());
        verify(fileService, never()).getFileMetadata(anyLong(), anyLong(), anyString());
    }

    @Test
    void 영구_삭제는_본_버전을_넘기고_소유자만_할_수_있다() throws Exception {
        mockMvc.perform(delete("/users/1/sync-folders/10/files/7/purge").param("baseVersion", "3")
                        .with(authentication(authOf(1L))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").exists());
        verify(fileService).purgeFile(1L, 10L, 7L, 3);

        mockMvc.perform(delete("/users/1/sync-folders/10/files/8/purge").with(authentication(authOf(2L))))
                .andExpect(status().isForbidden());
        verify(fileService, never()).purgeFile(anyLong(), anyLong(), org.mockito.ArgumentMatchers.eq(8L), any());
    }

    @Test
    void 되살아난_파일의_영구_삭제는_409와_현재_상태를_돌려준다() throws Exception {
        org.mockito.Mockito.doThrow(new ConflictException("삭제된 파일만 영구 삭제할 수 있습니다", change("a.txt", 4, false, 9)))
                .when(fileService).purgeFile(1L, 10L, 7L, 3);

        mockMvc.perform(delete("/users/1/sync-folders/10/files/7/purge").param("baseVersion", "3")
                        .with(authentication(authOf(1L))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.current.version").value(4))
                .andExpect(jsonPath("$.current.deleted").value(false))
                .andExpect(jsonPath("$.current.purged").value(false));
    }
}
