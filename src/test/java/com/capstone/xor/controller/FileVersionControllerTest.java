package com.capstone.xor.controller;

import com.capstone.xor.entity.FileMeta;
import com.capstone.xor.entity.FileVersion;
import com.capstone.xor.entity.VersionType;
import com.capstone.xor.entity.SyncFolder;
import com.capstone.xor.entity.User;
import com.capstone.xor.repository.FileMetaRepository;
import com.capstone.xor.repository.FileVersionRepository;
import com.capstone.xor.security.JwtUtil;
import com.capstone.xor.service.DiffService;
import com.capstone.xor.util.FileUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 복원 응답(docs/design.md 2.4 복원 4번): 원래 파일명 헤더, 응답 후 임시 디렉터리 정리, 실패 시 파일 대신 오류.
 */
@WebMvcTest(FileVersionController.class)
class FileVersionControllerTest {

    private static final long USER_ID = 1L;
    private static final long FOLDER_ID = 10L;
    private static final long FILE_ID = 100L;

    @Autowired private MockMvc mockMvc;

    @MockitoBean private DiffService diffService;
    @MockitoBean private FileMetaRepository fileMetaRepository;
    @MockitoBean private FileVersionRepository fileVersionRepository;
    @MockitoBean private FileUtil fileUtil;
    @MockitoBean private JwtUtil jwtUtil;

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

    @BeforeEach
    void setUp() {
        doCallRealMethod().when(fileUtil).deleteWorkDir(any());
        doCallRealMethod().when(fileUtil).deleteDirectoryRecursively(any());
    }

    private void givenFile(String originalName) {
        User user = new User();
        user.setId(USER_ID);
        SyncFolder folder = new SyncFolder();
        folder.setId(FOLDER_ID);
        folder.setUser(user);
        FileMeta fileMeta = new FileMeta();
        fileMeta.setId(FILE_ID);
        fileMeta.setUser(user);
        fileMeta.setSyncFolder(folder);
        fileMeta.setOriginalName(originalName);
        when(fileMetaRepository.findById(FILE_ID)).thenReturn(Optional.of(fileMeta));
    }

    // DiffService가 돌려주는 것과 같은 모양: 요청 전용 임시 디렉터리 안의 복원본
    private Path givenRestored(int version, byte[] content) throws Exception {
        Path workDir = Files.createTempDirectory("xor-test-restore-");
        Path file = Files.write(workDir.resolve("v" + version), content);
        when(diffService.restoreFileToVersion(FILE_ID, version))
                .thenReturn(new DiffService.RestoredFile(file, workDir));
        return workDir;
    }

    private static String url(int version) {
        return "/users/" + USER_ID + "/sync-folders/" + FOLDER_ID + "/files/" + FILE_ID + "/" + version;
    }

    // filename*=UTF-8''... 값을 꺼내 퍼센트 디코딩한다 (JS의 decodeURIComponent와 같은 결과)
    private static String decodeFilenameStar(String header) {
        Matcher m = Pattern.compile("filename\\*=UTF-8''([^;]+)").matcher(header);
        assertTrue(m.find(), header);
        assertFalse(m.group(1).contains("+"), "공백은 +가 아니라 %20이어야 한다: " + header);
        return URLDecoder.decode(m.group(1), StandardCharsets.UTF_8);
    }

    private static String decodeFilenameQuoted(String header) {
        Matcher m = Pattern.compile("filename=\"([^\"]*)\"").matcher(header);
        assertTrue(m.find(), header);
        return URLDecoder.decode(m.group(1), StandardCharsets.UTF_8);
    }

    @Test
    void 복원본을_원래_파일명으로_내려주고_응답_후_임시_디렉터리를_지운다() throws Exception {
        givenFile("a.txt");
        byte[] content = "복원된 내용\n".getBytes(StandardCharsets.UTF_8);
        Path workDir = givenRestored(3, content);

        MvcResult result = mockMvc.perform(get(url(3)).with(authentication(authOf(USER_ID))))
                .andExpect(status().isOk())
                .andReturn();

        assertArrayEquals(content, result.getResponse().getContentAsByteArray());
        assertEquals("3", result.getResponse().getHeader("X-File-Version"));
        String disposition = result.getResponse().getHeader("Content-Disposition");
        assertEquals("attachment; filename=\"a.txt\"; filename*=UTF-8''a.txt", disposition);
        assertFalse(Files.exists(workDir), "응답을 보낸 뒤에는 임시 디렉터리가 없어야 한다");
    }

    @Test
    void 한글_공백_특수문자_파일명이_헤더에서_그대로_복원된다() throws Exception {
        List<String> names = List.of(
                "졸업 논문 초안.docx",
                "a+b %20 #1 & c.txt",
                "별*표 (최종)~'v2'.md",
                "세미;콜론,쉼표=\"따옴표\".txt");
        int version = 1;
        for (String name : names) {
            givenFile(name);
            Path workDir = givenRestored(version, new byte[]{1, 2, 3});

            String disposition = mockMvc.perform(get(url(version)).with(authentication(authOf(USER_ID))))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getHeader("Content-Disposition");

            assertNotNull(disposition);
            assertTrue(disposition.chars().allMatch(c -> c >= 0x20 && c < 0x7f), "헤더는 ASCII여야 한다: " + disposition);
            assertEquals(name, decodeFilenameStar(disposition));
            assertEquals(name, decodeFilenameQuoted(disposition));
            assertFalse(Files.exists(workDir));
            version++;
        }
    }

    @Test
    void 복원에_실패하면_파일_대신_오류를_돌려준다() throws Exception {
        givenFile("a.txt");
        when(diffService.restoreFileToVersion(FILE_ID, 2))
                .thenThrow(new IllegalStateException("버전 2 복원 검증 실패"));

        MvcResult result = mockMvc.perform(get(url(2)).with(authentication(authOf(USER_ID))))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.status").value(500))
                .andReturn();

        assertNull(result.getResponse().getHeader("Content-Disposition"));
    }

    // ───── 버전 메모 ─────

    private static String noteUrl(int version) {
        return "/users/" + USER_ID + "/sync-folders/" + FOLDER_ID + "/files/" + FILE_ID + "/versions/" + version + "/note";
    }

    private static String noteBody(String note) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(java.util.Map.of("note", note));
    }

    private FileVersion givenVersion(int version, String note) {
        FileVersion v = FileVersion.builder()
                .id(1000L + version).versionNumber(version).type(VersionType.SNAPSHOT)
                .s3Key("k").hash("h").originalSize(10).storedSize(10).note(note).build();
        when(fileVersionRepository.findByFileMeta_IdAndVersionNumber(FILE_ID, version)).thenReturn(Optional.of(v));
        when(fileVersionRepository.save(any(FileVersion.class))).thenAnswer(inv -> inv.getArgument(0));
        return v;
    }

    @Test
    void 메모를_저장하면_앞뒤_공백을_떼고_응답과_목록에_나온다() throws Exception {
        givenFile("a.txt");
        FileVersion v = givenVersion(2, null);

        mockMvc.perform(put(noteUrl(2)).with(authentication(authOf(USER_ID)))
                        .contentType(MediaType.APPLICATION_JSON).content(noteBody("  2장 실험 설계 문단 추가\n")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versionNumber").value(2))
                .andExpect(jsonPath("$.note").value("2장 실험 설계 문단 추가"));
        assertEquals("2장 실험 설계 문단 추가", v.getNote());

        when(fileVersionRepository.findByFileMeta_IdOrderByVersionNumberAsc(FILE_ID)).thenReturn(List.of(v));
        mockMvc.perform(get("/users/" + USER_ID + "/sync-folders/" + FOLDER_ID + "/files/" + FILE_ID + "/versions")
                        .with(authentication(authOf(USER_ID))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].note").value("2장 실험 설계 문단 추가"));
    }

    @Test
    void 빈_메모는_메모를_지운다() throws Exception {
        givenFile("a.txt");
        FileVersion v = givenVersion(1, "예전 메모");

        mockMvc.perform(put(noteUrl(1)).with(authentication(authOf(USER_ID)))
                        .contentType(MediaType.APPLICATION_JSON).content(noteBody("   ")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.note").doesNotExist());
        assertNull(v.getNote());
    }

    @Test
    void 메모는_500자까지이고_넘으면_400이다() throws Exception {
        givenFile("a.txt");
        FileVersion v = givenVersion(1, null);

        mockMvc.perform(put(noteUrl(1)).with(authentication(authOf(USER_ID)))
                        .contentType(MediaType.APPLICATION_JSON).content(noteBody("가".repeat(500))))
                .andExpect(status().isOk());
        assertEquals(500, v.getNote().length());

        mockMvc.perform(put(noteUrl(1)).with(authentication(authOf(USER_ID)))
                        .contentType(MediaType.APPLICATION_JSON).content(noteBody("가".repeat(501))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
        assertEquals(500, v.getNote().length(), "거부된 메모는 저장되지 않는다");
    }

    @Test
    void 없는_버전의_메모는_404이다() throws Exception {
        givenFile("a.txt");
        when(fileVersionRepository.findByFileMeta_IdAndVersionNumber(FILE_ID, 9)).thenReturn(Optional.empty());

        mockMvc.perform(put(noteUrl(9)).with(authentication(authOf(USER_ID)))
                        .contentType(MediaType.APPLICATION_JSON).content(noteBody("메모")))
                .andExpect(status().isNotFound());
    }

    @Test
    void 다른_사용자나_다른_폴더의_파일에는_메모를_쓸_수_없다() throws Exception {
        givenFile("a.txt");
        givenVersion(1, null);

        mockMvc.perform(put(noteUrl(1)).with(authentication(authOf(2L)))
                        .contentType(MediaType.APPLICATION_JSON).content(noteBody("메모")))
                .andExpect(status().isForbidden());
        // 경로의 폴더가 파일의 폴더와 다르다
        mockMvc.perform(put("/users/" + USER_ID + "/sync-folders/99/files/" + FILE_ID + "/versions/1/note")
                        .with(authentication(authOf(USER_ID)))
                        .contentType(MediaType.APPLICATION_JSON).content(noteBody("메모")))
                .andExpect(status().isForbidden());

        verify(fileVersionRepository, never()).save(any());
    }

    @Test
    void 다른_사용자의_파일은_복원할_수_없다() throws Exception {
        givenFile("a.txt");

        mockMvc.perform(get(url(1)).with(authentication(authOf(2L))))
                .andExpect(status().isForbidden());

        verify(diffService, never()).restoreFileToVersion(any(), org.mockito.ArgumentMatchers.anyInt());
    }
}
