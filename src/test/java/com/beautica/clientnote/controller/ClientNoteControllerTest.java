package com.beautica.clientnote.controller;

import com.beautica.auth.JwtAuthenticationFilter;
import com.beautica.auth.JwtTokenProvider;
import com.beautica.auth.Role;
import com.beautica.client.provider.service.ClientRef;
import com.beautica.clientnote.dto.ClientNoteAuthorResponse;
import com.beautica.clientnote.dto.ClientNoteBlockResponse;
import com.beautica.clientnote.dto.ClientNoteResponse;
import com.beautica.clientnote.dto.ClientNotesListResponse;
import com.beautica.clientnote.exception.ClientNoteException;
import com.beautica.clientnote.service.ClientNoteService;
import com.beautica.common.security.AuthorizationService;
import com.beautica.common.exception.NotFoundException;
import com.beautica.config.WebMvcTestSupport;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(ClientNoteController.class)
@TestPropertySource(properties = "app.frontend.base-url=http://localhost:3000")
@Import(WebMvcTestSupport.class)
@DisplayName("ClientNoteController — phase 622 / 624 @WebMvcTest slice")
class ClientNoteControllerTest {

    private static final UUID BOOKING_ID = UUID.randomUUID();
    private static final String NOTE_URL = "/api/v1/bookings/" + BOOKING_ID + "/client-note";
    private static final byte[] JPEG = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x00};

    @TestConfiguration
    @EnableMethodSecurity
    static class TestSecurity {
        @Bean
        SecurityFilterChain testSecurityFilterChain(HttpSecurity http, JwtAuthenticationFilter jwtFilter)
                throws Exception {
            return http
                    .csrf(AbstractHttpConfigurer::disable)
                    .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                    .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
                    .exceptionHandling(ex -> ex.authenticationEntryPoint((req, res, exc) ->
                            res.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Unauthorized")))
                    .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class)
                    .build();
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ClientNoteService clientNoteService;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;

    @MockitoBean(name = "authz")
    private AuthorizationService authorizationService;

    private static RequestPostProcessor as(UUID userId, Role role) {
        var token = new UsernamePasswordAuthenticationToken(userId.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role.name())));
        token.setDetails(userId);
        return authentication(token);
    }

    private static ClientNoteResponse note() {
        return new ClientNoteResponse(UUID.randomUUID(), BOOKING_ID, Instant.parse("2026-12-01T10:00:00Z"),
                "Манікюр", "NAIL_SERVICE", "текст", List.of(), null,
                new ClientNoteAuthorResponse(UUID.randomUUID(), "Майстер", false, false), true, 0L);
    }

    private static final String PHOTOS_URL = NOTE_URL + "/photos";

    private static MockHttpServletRequestBuilder putJson(String url, String json) {
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(url)
                .contentType(MediaType.APPLICATION_JSON).content(json);
    }

    private static MockMultipartHttpServletRequestBuilder photoPost(String... fileNames) {
        MockMultipartHttpServletRequestBuilder builder = multipart(PHOTOS_URL);
        for (String name : fileNames) {
            builder.file(new MockMultipartFile("file", name, "image/jpeg", JPEG));
        }
        return builder;
    }

    @Test
    @DisplayName("PUT 200 passes text and version to saveText, principal id from auth, no-store")
    void should_return200AndNoStore_when_putValid() throws Exception {
        UUID userId = UUID.randomUUID();
        when(clientNoteService.saveText(eq(userId), eq(Role.INDEPENDENT_MASTER), eq(BOOKING_ID), eq("Алергія"), eq(3L))).thenReturn(note());

        mockMvc.perform(putJson(NOTE_URL, "{\"text\":\"Алергія\",\"version\":3}")
                        .with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.data.version").value(0));

        verify(clientNoteService).saveText(userId, Role.INDEPENDENT_MASTER, BOOKING_ID, "Алергія", 3L);
    }

    @Test
    @DisplayName("PUT with a null text and a null version is passed through as nulls (the service decides)")
    void should_passNulls_when_textAndVersionNull() throws Exception {
        UUID userId = UUID.randomUUID();
        when(clientNoteService.saveText(userId, Role.INDEPENDENT_MASTER, BOOKING_ID, null, null)).thenReturn(note());

        mockMvc.perform(putJson(NOTE_URL, "{\"text\":null,\"version\":null}")
                        .with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isOk());

        verify(clientNoteService).saveText(userId, Role.INDEPENDENT_MASTER, BOOKING_ID, null, null);
    }

    @Test
    @DisplayName("PUT hands the raw text to the service unchanged (length and control-char rules live in the service, so no rejected value is logged)")
    void should_passRawText_when_longOrWithControlChars() throws Exception {
        UUID userId = UUID.randomUUID();
        when(clientNoteService.saveText(eq(userId), eq(Role.INDEPENDENT_MASTER), eq(BOOKING_ID), any(), any())).thenReturn(note());

        mockMvc.perform(putJson(NOTE_URL, "{\"text\":\"" + "a".repeat(2001) + "\"}")
                        .with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isOk());
        mockMvc.perform(putJson(NOTE_URL, "{\"text\":\"a\\u0007b\"}").with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isOk());

        verify(clientNoteService).saveText(userId, Role.INDEPENDENT_MASTER, BOOKING_ID, "a".repeat(2001), null);
        verify(clientNoteService).saveText(userId, Role.INDEPENDENT_MASTER, BOOKING_ID, "a\u0007b", null);
    }

    @Test
    @DisplayName("PUT 400 when the body is not JSON-parsable, service untouched")
    void should_return400_when_bodyMalformed() throws Exception {
        mockMvc.perform(putJson(NOTE_URL, "{not json").with(as(UUID.randomUUID(), Role.INDEPENDENT_MASTER)))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(clientNoteService);
    }

    @Test
    @DisplayName("PUT is JSON only: a multipart body is 415, service untouched")
    void should_return415_when_putIsMultipart() throws Exception {
        MockMultipartHttpServletRequestBuilder form = multipart(NOTE_URL);
        form.with(r -> {
            r.setMethod("PUT");
            return r;
        });

        mockMvc.perform(form.param("text", "x").with(as(UUID.randomUUID(), Role.INDEPENDENT_MASTER)))
                .andExpect(status().isUnsupportedMediaType());

        verifyNoInteractions(clientNoteService);
    }

    @Test
    @DisplayName("photo POST 201 passes the single file and version to addPhoto, no-store")
    void should_return201AndNoStore_when_photoPosted() throws Exception {
        UUID userId = UUID.randomUUID();
        when(clientNoteService.addPhoto(eq(userId), eq(Role.INDEPENDENT_MASTER), eq(BOOKING_ID), any(), eq(4L))).thenReturn(note());

        mockMvc.perform(photoPost("a.jpg").param("version", "4").with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));

        ArgumentCaptor<MultipartFile> file = ArgumentCaptor.forClass(MultipartFile.class);
        verify(clientNoteService).addPhoto(eq(userId), eq(Role.INDEPENDENT_MASTER), eq(BOOKING_ID), file.capture(), eq(4L));
        assertThat(file.getValue().getOriginalFilename()).isEqualTo("a.jpg");
    }

    @Test
    @DisplayName("photo POST without a version passes null")
    void should_passNullVersion_when_photoPostedWithoutVersion() throws Exception {
        UUID userId = UUID.randomUUID();
        when(clientNoteService.addPhoto(eq(userId), eq(Role.INDEPENDENT_MASTER), eq(BOOKING_ID), any(), isNull())).thenReturn(note());

        mockMvc.perform(photoPost("a.jpg").with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isCreated());
    }

    @Test
    @DisplayName("photo POST 400 with two file parts or none, service untouched")
    void should_return400_when_zeroOrTwoFileParts() throws Exception {
        UUID userId = UUID.randomUUID();

        mockMvc.perform(photoPost("a.jpg", "b.jpg").with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(multipart(PHOTOS_URL).param("version", "1").with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(clientNoteService);
    }

    @Test
    @DisplayName("photo DELETE 200 passes photoId and version, no-store; a missing version is 400")
    void should_return200_when_photoDeleted() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID photoId = UUID.randomUUID();
        when(clientNoteService.deletePhoto(userId, Role.INDEPENDENT_MASTER, BOOKING_ID, photoId, 6L)).thenReturn(note());

        mockMvc.perform(delete(PHOTOS_URL + "/" + photoId).param("version", "6")
                        .with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
        mockMvc.perform(delete(PHOTOS_URL + "/" + photoId).with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isBadRequest());

        verify(clientNoteService).deletePhoto(userId, Role.INDEPENDENT_MASTER, BOOKING_ID, photoId, 6L);
    }

    @Test
    @DisplayName("ClientNoteException maps to its status and {data:{code}}: EMPTY 400, NOT_WRITABLE / CONFLICT / PHOTO_LIMIT_REACHED 409")
    void should_mapCodes_when_serviceThrowsClientNoteException() throws Exception {
        UUID userId = UUID.randomUUID();
        when(clientNoteService.saveText(eq(userId), eq(Role.INDEPENDENT_MASTER), eq(BOOKING_ID), any(), any()))
                .thenThrow(new ClientNoteException(ClientNoteException.Code.CLIENT_NOTE_EMPTY))
                .thenThrow(new ClientNoteException(ClientNoteException.Code.CLIENT_NOTE_NOT_WRITABLE))
                .thenThrow(new ClientNoteException(ClientNoteException.Code.CLIENT_NOTE_CONFLICT));
        when(clientNoteService.addPhoto(eq(userId), eq(Role.INDEPENDENT_MASTER), eq(BOOKING_ID), any(), any()))
                .thenThrow(new ClientNoteException(ClientNoteException.Code.CLIENT_NOTE_PHOTO_LIMIT_REACHED));

        mockMvc.perform(putJson(NOTE_URL, "{}").with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.data.code").value("CLIENT_NOTE_EMPTY"));
        mockMvc.perform(putJson(NOTE_URL, "{}").with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.data.code").value("CLIENT_NOTE_NOT_WRITABLE"));
        mockMvc.perform(putJson(NOTE_URL, "{}").with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.data.code").value("CLIENT_NOTE_CONFLICT"));
        mockMvc.perform(photoPost("a.jpg").with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.code").value("CLIENT_NOTE_PHOTO_LIMIT_REACHED"));
    }

    @Test
    @DisplayName("GET block 200 with no-store; a foreign booking is the service's 404")
    void should_returnBlockAndMap404_when_get() throws Exception {
        UUID userId = UUID.randomUUID();
        when(clientNoteService.getBlock(userId, Role.INDEPENDENT_MASTER, BOOKING_ID))
                .thenReturn(new ClientNoteBlockResponse(null, null, 0, true))
                .thenThrow(new NotFoundException("Booking not found"));

        mockMvc.perform(get(NOTE_URL).with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.data.writable").value(true));
        mockMvc.perform(get(NOTE_URL).with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("DELETE 204 with no-store, principal id from auth")
    void should_return204_when_delete() throws Exception {
        UUID userId = UUID.randomUUID();

        mockMvc.perform(delete(NOTE_URL).with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));

        verify(clientNoteService).delete(userId, Role.INDEPENDENT_MASTER, BOOKING_ID);
    }

    @Test
    @DisplayName("both list routes 200 with no-store")
    void should_return200_when_lists() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        when(clientNoteService.listForClient(eq(userId), eq(Role.INDEPENDENT_MASTER), any())).thenReturn(
                new ClientNotesListResponse(List.of(note()), List.of(), ClientNotesListResponse.ViewerRole.MASTER));

        mockMvc.perform(get("/api/v1/masters/me/clients/users/" + clientId + "/notes")
                        .with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.data.viewerRole").value("MASTER"));
        mockMvc.perform(get("/api/v1/masters/me/clients/guests/" + BOOKING_ID + "/notes")
                        .with(as(userId, Role.INDEPENDENT_MASTER)))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
    }

    private static final java.util.Set<Role> WRITERS =
            java.util.EnumSet.of(Role.INDEPENDENT_MASTER, Role.SALON_MASTER, Role.SALON_OWNER);

    @ParameterizedTest
    @EnumSource(Role.class)
    @DisplayName("gate matrix (624 D9): the four writes admit INDEPENDENT_MASTER / SALON_MASTER / SALON_OWNER only; SALON_ADMIN and CLIENT are 403")
    void should_gateWrites_when_roleVaries(Role role) throws Exception {
        UUID userId = UUID.randomUUID();
        when(clientNoteService.saveText(any(), any(), any(), any(), any())).thenReturn(note());
        when(clientNoteService.addPhoto(any(), any(), any(), any(), any())).thenReturn(note());
        when(clientNoteService.deletePhoto(any(), any(), any(), any(), any())).thenReturn(note());
        int ok = WRITERS.contains(role) ? 200 : 403;

        mockMvc.perform(putJson(NOTE_URL, "{\"text\":\"x\"}").with(as(userId, role)))
                .andExpect(status().is(ok));
        mockMvc.perform(photoPost("a.jpg").with(as(userId, role))).andExpect(status().is(ok == 200 ? 201 : 403));
        mockMvc.perform(delete(PHOTOS_URL + "/" + UUID.randomUUID()).param("version", "0").with(as(userId, role)))
                .andExpect(status().is(ok));
        mockMvc.perform(delete(NOTE_URL).with(as(userId, role))).andExpect(status().is(ok == 200 ? 204 : 403));

        if (!WRITERS.contains(role)) {
            verifyNoInteractions(clientNoteService);
        }
    }

    @ParameterizedTest
    @EnumSource(Role.class)
    @DisplayName("gate matrix: the block read admits every role but CLIENT")
    void should_gateBlock_when_roleVaries(Role role) throws Exception {
        UUID userId = UUID.randomUUID();
        when(clientNoteService.getBlock(any(), any(), any()))
                .thenReturn(new ClientNoteBlockResponse(null, null, 0, false));

        mockMvc.perform(get(NOTE_URL).with(as(userId, role)))
                .andExpect(status().is(role == Role.CLIENT ? 403 : 200));

        if (role == Role.CLIENT) {
            verifyNoInteractions(clientNoteService);
        } else {
            verify(clientNoteService).getBlock(userId, role, BOOKING_ID);
        }
    }

    @ParameterizedTest
    @EnumSource(Role.class)
    @DisplayName("gate matrix: the /masters/me lists admit INDEPENDENT_MASTER and SALON_MASTER only")
    void should_gateMasterLists_when_roleVaries(Role role) throws Exception {
        UUID userId = UUID.randomUUID();
        when(clientNoteService.listForClient(any(), any(), any())).thenReturn(
                new ClientNotesListResponse(List.of(), List.of(), ClientNotesListResponse.ViewerRole.MASTER));
        boolean allowed = role == Role.INDEPENDENT_MASTER || role == Role.SALON_MASTER;

        mockMvc.perform(get("/api/v1/masters/me/clients/users/" + UUID.randomUUID() + "/notes").with(as(userId, role)))
                .andExpect(status().is(allowed ? 200 : 403));
        mockMvc.perform(get("/api/v1/masters/me/clients/guests/" + BOOKING_ID + "/notes").with(as(userId, role)))
                .andExpect(status().is(allowed ? 200 : 403));

        if (!allowed) {
            verifyNoInteractions(clientNoteService);
        }
    }

    @ParameterizedTest
    @EnumSource(Role.class)
    @DisplayName("gate matrix (624 D5): the salon lists admit SALON_OWNER / SALON_ADMIN who manage the salon, every other role is 403")
    void should_gateSalonLists_when_roleVaries(Role role) throws Exception {
        UUID userId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        when(authorizationService.canManageSalon(any(), eq(salonId))).thenReturn(true);
        when(clientNoteService.listForSalon(any(), any(), any(), any())).thenReturn(new ClientNotesListResponse(
                List.of(note()), List.of(), ClientNotesListResponse.ViewerRole.OWNER));
        boolean allowed = role == Role.SALON_OWNER || role == Role.SALON_ADMIN;

        mockMvc.perform(get("/api/v1/salons/" + salonId + "/clients/users/" + clientId + "/notes")
                        .with(as(userId, role)))
                .andExpect(status().is(allowed ? 200 : 403));
        mockMvc.perform(get("/api/v1/salons/" + salonId + "/clients/guests/" + BOOKING_ID + "/notes")
                        .with(as(userId, role)))
                .andExpect(status().is(allowed ? 200 : 403));

        if (allowed) {
            verify(clientNoteService).listForSalon(userId, role, salonId, new ClientRef.Registered(clientId));
            verify(clientNoteService).listForSalon(userId, role, salonId, new ClientRef.GuestAnchor(BOOKING_ID));
        } else {
            verifyNoInteractions(clientNoteService);
        }
    }

    @Test
    @DisplayName("S7: an owner / admin who does not manage the salon is 403 on both salon lists, service untouched")
    void should_return403_when_salonNotManaged() throws Exception {
        UUID salonId = UUID.randomUUID();
        when(authorizationService.canManageSalon(any(), eq(salonId))).thenReturn(false);

        for (Role role : List.of(Role.SALON_OWNER, Role.SALON_ADMIN)) {
            mockMvc.perform(get("/api/v1/salons/" + salonId + "/clients/users/" + UUID.randomUUID() + "/notes")
                            .with(as(UUID.randomUUID(), role)))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get("/api/v1/salons/" + salonId + "/clients/guests/" + BOOKING_ID + "/notes")
                            .with(as(UUID.randomUUID(), role)))
                    .andExpect(status().isForbidden());
        }

        verifyNoInteractions(clientNoteService);
    }

    @Test
    @DisplayName("a salon list answers viewerRole and the authors array (isOwner / left) with no-store")
    void should_returnViewerRoleAndAuthors_when_salonList() throws Exception {
        UUID salonId = UUID.randomUUID();
        when(authorizationService.canManageSalon(any(), eq(salonId))).thenReturn(true);
        when(clientNoteService.listForSalon(any(), any(), any(), any())).thenReturn(new ClientNotesListResponse(
                List.of(note()), List.of(new ClientNoteAuthorResponse(null, "Анна Коваль", true, false),
                new ClientNoteAuthorResponse(UUID.randomUUID(), "Олена", false, true)),
                ClientNotesListResponse.ViewerRole.ADMIN));

        mockMvc.perform(get("/api/v1/salons/" + salonId + "/clients/users/" + UUID.randomUUID() + "/notes")
                        .with(as(UUID.randomUUID(), Role.SALON_ADMIN)))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.data.viewerRole").value("ADMIN"))
                .andExpect(jsonPath("$.data.authors[0].left").value(true))
                .andExpect(jsonPath("$.data.authors[1].isOwner").value(true));
    }

    @Test
    @DisplayName("anonymous callers get 401 on all routes")
    void should_return401_when_anonymous() throws Exception {
        mockMvc.perform(get(NOTE_URL)).andExpect(status().isUnauthorized());
        mockMvc.perform(putJson(NOTE_URL, "{\"text\":\"x\"}")).andExpect(status().isUnauthorized());
        mockMvc.perform(photoPost("a.jpg")).andExpect(status().isUnauthorized());
        mockMvc.perform(delete(PHOTOS_URL + "/" + UUID.randomUUID()).param("version", "0"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(delete(NOTE_URL)).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/masters/me/clients/users/" + UUID.randomUUID() + "/notes"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(clientNoteService);
    }
}
