package ru.urfu.modeusbot.auth;

import java.io.IOException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Base64;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import ru.urfu.modeusbot.modeus.ModeusException;
import ru.urfu.modeusbot.modeus.ModeusException.Reason;

@Component
class TokenClaimsReader {

    private final ObjectMapper json;

    TokenClaimsReader(ObjectMapper json) {
        this.json = json;
    }

    JsonNode read(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3) {
                throw new IllegalArgumentException();
            }
            JsonNode claims = json.readTree(Base64.getUrlDecoder().decode(parts[1]));
            if (claims == null || !claims.isObject()) {
                throw new IllegalArgumentException();
            }
            return claims;
        } catch (IOException | IllegalArgumentException exception) {
            throw new ModeusException(Reason.SIGN_IN_FAILED, "Не удалось прочитать метаданные токена Modeus.");
        }
    }

    Instant expiresAt(JsonNode claims) {
        if (!claims.path("exp").canConvertToLong()) {
            throw new ModeusException(Reason.SIGN_IN_FAILED, "В токене Modeus отсутствует срок действия exp.");
        }
        try {
            return Instant.ofEpochSecond(claims.path("exp").asLong());
        } catch (DateTimeException exception) {
            throw new ModeusException(Reason.SIGN_IN_FAILED, "Некорректный срок действия токена Modeus.");
        }
    }

    String personId(JsonNode claims) {
        String personId = claims.path("person_id").asText("");
        if (personId.isBlank()) {
            throw new ModeusException(Reason.SIGN_IN_FAILED, "В токене нет person_id.");
        }
        return personId;
    }
}
