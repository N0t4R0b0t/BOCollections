package com.bocollections.backend.config;

import com.bocollections.backend.util.JwtProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;

class JwtAuthenticationFilterTest {

    private final JwtProvider provider;
    private final JwtAuthenticationFilter filter;

    JwtAuthenticationFilterTest() {
        JwtProperties props = new JwtProperties();
        props.setSecret("3f2a9c1d8e7b6a5f4e3d2c1b0a9f8e7d6c5b4a39281706f5e4d3c2b1a0f9e8d7");
        provider = new JwtProvider(props);
        filter = new JwtAuthenticationFilter(provider);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private boolean authenticated(MockHttpServletRequest req) throws Exception {
        SecurityContextHolder.clearContext();
        filter.doFilter(req, new MockHttpServletResponse(), new MockFilterChain());
        return SecurityContextHolder.getContext().getAuthentication() != null;
    }

    private MockHttpServletRequest bearer(String uri, String token) {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", uri);
        req.setRequestURI(uri);
        req.addHeader("Authorization", "Bearer " + token);
        return req;
    }

    private MockHttpServletRequest media(String token) {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/x/media/1");
        req.setRequestURI("/x/media/1");
        req.setParameter("token", token);
        return req;
    }

    @Test
    void bearerAccessTokenAuthenticates() throws Exception {
        assertThat(authenticated(bearer("/collections", provider.generateAccessToken(1L)))).isTrue();
    }

    @Test
    void bearerRefreshTokenDoesNotAuthenticate() throws Exception {
        assertThat(authenticated(bearer("/collections", provider.generateRefreshToken(1L)))).isFalse();
    }

    @Test
    void mediaQueryParamAcceptsAccessOnly() throws Exception {
        assertThat(authenticated(media(provider.generateAccessToken(1L)))).isTrue();
        assertThat(authenticated(media(provider.generateRefreshToken(1L)))).isFalse();
    }
}
