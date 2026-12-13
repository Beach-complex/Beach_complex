package com.beachcheck.global.security;

import com.beachcheck.user.domain.User;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.UnsupportedJwtException;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class JwtUtils {

  private static final Logger log = LoggerFactory.getLogger(JwtUtils.class);
  private final SecretKey key;
  private final long accessTokenExpiration;
  private final long refreshTokenExpiration;

  public JwtUtils(JwtProperties jwtProperties) {
    this.key = Keys.hmacShaKeyFor(jwtProperties.getSecret().getBytes(StandardCharsets.UTF_8));
    this.accessTokenExpiration = jwtProperties.getAccessTokenExpiration();
    this.refreshTokenExpiration = jwtProperties.getRefreshTokenExpiration();
  }

  public String generateAccessToken(User user) {
    // TODO(OAuth): OAuth 사용자 식별/권한 매핑을 위한 클레임(issuer, provider, providerUserId 등) 정책 확정.
    Date now = new Date();
    Date expiryDate = new Date(now.getTime() + accessTokenExpiration);

    return Jwts.builder()
        .subject(user.getId().toString())
        .claim("type", "access")
        .claim("email", user.getEmail()) // 페이로드 사용자 정의 속성 추가
        .claim("role", user.getRole().name())
        .issuedAt(now)
        .expiration(expiryDate)
        .signWith(key)
        .compact();
  }

  public String generateRefreshToken(User user) {
    Date now = new Date();
    Date expiryDate = new Date(now.getTime() + refreshTokenExpiration);

    return Jwts.builder()
        .subject(user.getId().toString())
        .claim("type", "refresh")
        .issuedAt(now)
        .expiration(expiryDate)
        .signWith(key)
        .compact();
  }

  public Optional<UUID> parseAccessTokenUserId(String token) {
    Claims claims;
    try {
      claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
    } catch (SecurityException | MalformedJwtException e) {
      log.info("Invalid JWT signature: {}", e.getMessage());
      return Optional.empty();
    } catch (ExpiredJwtException e) {
      log.info("Expired token: {}", e.getMessage());
      return Optional.empty();
    } catch (UnsupportedJwtException e) {
      log.info("Unsupported token: {}", e.getMessage());
      return Optional.empty();
    } catch (IllegalArgumentException e) {
      log.info("JWT claims string is empty: {}", e.getMessage());
      return Optional.empty();
    }

    String tokenType = claims.get("type", String.class);
    // Backward compatibility: tokens without "type" are treated as access tokens.
    if (tokenType != null && !"access".equals(tokenType)) {
      return Optional.empty();
    }
    return Optional.of(UUID.fromString(claims.getSubject()));
  }

  public long getAccessTokenExpiration() {
    return accessTokenExpiration / 1000; // Convert to seconds
  }

  public long getRefreshTokenExpirationMillis() {
    return refreshTokenExpiration;
  }
}
