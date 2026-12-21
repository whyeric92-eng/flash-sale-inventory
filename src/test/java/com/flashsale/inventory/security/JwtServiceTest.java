package com.flashsale.inventory.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import javax.crypto.SecretKey;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.flashsale.inventory.entity.Role;

import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Encoders;

class JwtServiceTest {
    private final SecretKey key = Jwts.SIG.HS256.key().build();
    private final JwtService service = new JwtService(
            new JwtProperties(Encoders.BASE64.encode(key.getEncoded()), 5));

    @ParameterizedTest
    @EnumSource(Role.class)
    void extractsUserIdAndRole(Role role) {
        String token = service.generateToken(42L, role);
        assertEquals(new JwtService.JwtPrincipal(42L, role), service.extractPrincipal(token));
    }

    @Test
    void rejectsLegacyTokenWithoutRole() {
        String token = Jwts.builder().subject("42").signWith(key).compact();
        assertThrows(JwtException.class, () -> service.extractPrincipal(token));
    }

    @Test
    void rejectsUnknownRole() {
        String token = Jwts.builder().subject("42").claim("role", "UNKNOWN").signWith(key).compact();
        assertThrows(IllegalArgumentException.class, () -> service.extractPrincipal(token));
    }
}
