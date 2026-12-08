package ru.urfu.modeusbot.auth;

import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import ru.urfu.modeusbot.config.ModeusAuthProperties;
import ru.urfu.modeusbot.config.ModeusProperties;
import ru.urfu.modeusbot.modeus.ModeusException;
import ru.urfu.modeusbot.modeus.ModeusException.Reason;

@Component
class ModeusSsoAuthenticator {

    private static final int MAX_STEPS = 25;
    private static final String CONFIG_PATH = "/schedule-calendar/assets/app.config.json";
    private final ModeusProperties properties;
    private final ModeusAuthProperties auth;
    private final TokenClaimsReader claimsReader;
    private final ObjectMapper json;

    ModeusSsoAuthenticator(ModeusProperties properties, ModeusAuthProperties auth,
                           TokenClaimsReader claimsReader, ObjectMapper json) {
        this.properties = properties;
        this.auth = auth;
        this.claimsReader = claimsReader;
        this.json = json;
    }

    ModeusSession login() {
        if (!StringUtils.hasText(auth.username()) || !StringUtils.hasText(auth.password())) {
            throw new ModeusException(Reason.CONFIGURATION, "Для SSO задайте MODEUS_USERNAME и MODEUS_PASSWORD.");
        }
        try (var client = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()) {
            return login(client);
        }
    }

    ModeusSession login(HttpClient client) {
        try {
            String clientId = loadClientId(client);
            String state = UUID.randomUUID().toString();
            String nonce = UUID.randomUUID().toString();
            URI callback = properties.baseUrl().resolve("/schedule-calendar/my");
            HttpRequest request = requestTo(authorizationUri(clientId, callback, state, nonce)).GET().build();
            boolean passwordSubmitted = false;

            for (int step = 0; step < MAX_STEPS; step++) {
                var response = send(client, request);
                int status = response.statusCode();
                if (status >= 300 && status < 400) {
                    URI next = redirectTarget(request.uri(), response);
                    if (next.getRawFragment() != null) {
                        return readSession(next, callback, state, nonce);
                    }
                    if ("POST".equals(request.method()) && (status == 307 || status == 308)) {
                        throw invalidResponse("SSO запросил неподдерживаемый повтор POST-запроса.");
                    }
                    request = requestTo(next).GET().build();
                    continue;
                }

                var document = Jsoup.parse(response.body());
                Element samlInput = document.selectFirst("input[name=SAMLResponse]");
                if (samlInput != null) {
                    request = samlRequest(request.uri(), samlInput);
                    continue;
                }

                Element passwordInput = document.selectFirst("input[name=Password]");
                if (passwordInput == null) {
                    throw new ModeusException(Reason.SIGN_IN_FAILED,
                            "Вход SSO требует дополнительного действия или форма входа изменилась.");
                }
                if (passwordSubmitted) {
                    throw new ModeusException(Reason.SIGN_IN_FAILED, "SSO повторно запросил логин и пароль.");
                }
                request = passwordRequest(request.uri(), passwordInput);
                passwordSubmitted = true;
            }
            throw invalidResponse("Превышено число шагов авторизации Modeus.");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ModeusException(Reason.NETWORK, "Вход в Modeus прерван.");
        } catch (JsonProcessingException exception) {
            throw invalidResponse("Modeus вернул конфигурацию приложения в неожиданном формате вместо JSON.");
        } catch (IllegalArgumentException exception) {
            throw invalidResponse("Modeus вернул некорректные данные авторизации.");
        }
    }

    private String loadClientId(HttpClient client) throws InterruptedException, JsonProcessingException {
        URI uri = properties.baseUrl().resolve(CONFIG_PATH);
        var config = json.readTree(send(client, requestTo(uri).GET().build()).body());
        String clientId = config == null ? "" : config.path("wso").path("clientId").asText("");
        if (clientId.isBlank()) {
            throw invalidResponse("Modeus не вернул clientId в конфигурации приложения.");
        }
        return clientId;
    }

    private URI authorizationUri(String clientId, URI callback, String state, String nonce) {
        return URI.create(auth.authUrl().resolve("/oauth2/authorize") + "?" + encode(Map.of(
                "response_type", "id_token token", "client_id", clientId,
                "redirect_uri", callback.toString(), "scope", "openid", "state", state, "nonce", nonce)));
    }

    private URI redirectTarget(URI page, HttpResponse<String> response) {
        String location = response.headers().firstValue("Location").filter(StringUtils::hasText)
                .orElseThrow(() -> invalidResponse("В перенаправлении SSO отсутствует Location."));
        URI next = page.resolve(location);
        requireTrusted(next);
        return next;
    }

    private HttpRequest samlRequest(URI page, Element input) {
        Element form = input.closest("form");
        if (form == null) {
            throw invalidResponse("В SAML-ответе отсутствует форма отправки.");
        }
        URI target = formTarget(page, form);
        if (!sameOrigin(target, auth.authUrl())) {
            throw invalidResponse("SAML-форма ведёт на неожиданный сервер.");
        }
        return postForm(target, formFields(form));
    }

    private HttpRequest passwordRequest(URI page, Element input) {
        Element form = input.closest("form");
        if (form == null) {
            throw invalidResponse("На странице SSO отсутствует форма входа.");
        }
        URI target = formTarget(page, form);
        if (!sameOrigin(page, auth.ssoUrl()) || !sameOrigin(target, auth.ssoUrl())) {
            throw invalidResponse("Форма пароля находится вне доверенного сервера SSO УрФУ.");
        }
        var fields = formFields(form);
        fields.put("UserName", auth.username());
        fields.put("Password", auth.password());
        if (!StringUtils.hasText(fields.get("AuthMethod"))) {
            fields.put("AuthMethod", "FormsAuthentication");
        }
        return postForm(target, fields);
    }

    private HttpRequest.Builder requestTo(URI uri) {
        return HttpRequest.newBuilder(uri).timeout(properties.readTimeout())
                .header("User-Agent", "Mozilla/5.0 ModeusScheduleBot/0.0.1");
    }

    private HttpRequest postForm(URI target, Map<String, String> fields) {
        return requestTo(target).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(encode(fields))).build();
    }

    private HttpResponse<String> send(HttpClient client, HttpRequest request) throws InterruptedException {
        URI uri = request.uri();
        requireTrusted(uri);
        HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException exception) {
            throw ModeusException.networkFailure(stepName(request) + " (" + uri.getHost() + ")", exception);
        }
        int status = response.statusCode();
        if (status >= 400) {
            throw ModeusException.httpFailure(stepName(request) + " (" + uri.getHost() + ")", status);
        }
        return response;
    }

    private String stepName(HttpRequest request) {
        if (CONFIG_PATH.equals(request.uri().getPath())) {
            return "Загрузка конфигурации Modeus";
        }
        if ("GET".equals(request.method())) {
            return "Загрузка страницы входа в Modeus";
        }
        return sameOrigin(request.uri(), auth.ssoUrl()) ? "Отправка формы входа УрФУ" : "Передача ответа SSO в Modeus";
    }

    private ModeusSession readSession(URI uri, URI callback, String state, String nonce) {
        if (!sameOrigin(uri, callback) || !uri.getPath().equals(callback.getPath())) {
            throw invalidResponse("Токены пришли на неожиданный адрес возврата Modeus.");
        }
        var values = decode(uri.getRawFragment());
        if (!state.equals(values.get("state"))) {
            throw invalidResponse("Проверка state при входе в Modeus не пройдена.");
        }
        String idToken = values.get("id_token");
        if (!StringUtils.hasText(idToken)) {
            throw new ModeusException(Reason.SIGN_IN_FAILED, "Modeus не выдал id_token.");
        }
        var claims = claimsReader.read(idToken);
        if (!nonce.equals(claims.path("nonce").asText())) {
            throw invalidResponse("Проверка nonce при входе в Modeus не пройдена.");
        }
        var tokens = new ArrayList<String>();
        tokens.add(idToken);
        String accessToken = values.get("access_token");
        if (StringUtils.hasText(accessToken) && !idToken.equals(accessToken)) {
            tokens.add(accessToken);
        }
        return new ModeusSession(tokens, claimsReader.personId(claims), claimsReader.expiresAt(claims));
    }

    private URI formTarget(URI page, Element form) {
        URI target = page.resolve(form.attr("action"));
        requireTrusted(target);
        if (!"post".equalsIgnoreCase(form.attr("method"))) {
            throw invalidResponse("Форма авторизации не использует POST.");
        }
        return target;
    }

    private Map<String, String> formFields(Element form) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (Element input : form.select("input[name]:not([disabled])")) {
            fields.put(input.attr("name"), input.val());
        }
        return fields;
    }

    private void requireTrusted(URI uri) {
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null
                || !(sameOrigin(uri, properties.baseUrl()) || sameOrigin(uri, auth.authUrl())
                || sameOrigin(uri, auth.ssoUrl()))) {
            throw invalidResponse("Авторизация остановлена: переход за пределы доверенных HTTPS-серверов.");
        }
    }

    private boolean sameOrigin(URI first, URI second) {
        return first.getScheme() != null && first.getHost() != null
                && first.getScheme().equalsIgnoreCase(second.getScheme())
                && first.getHost().equalsIgnoreCase(second.getHost())
                && effectivePort(first) == effectivePort(second);
    }

    private int effectivePort(URI uri) {
        return uri.getPort() == -1 ? 443 : uri.getPort();
    }

    private String encode(Map<String, String> fields) {
        return fields.entrySet().stream()
                .map(entry -> URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    private Map<String, String> decode(String fragment) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (String pair : fragment.split("&")) {
            String[] parts = pair.split("=", 2);
            String key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            String value = parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
            if (fields.putIfAbsent(key, value) != null) {
                throw invalidResponse("Modeus вернул повторяющиеся параметры авторизации.");
            }
        }
        return fields;
    }

    private ModeusException invalidResponse(String message) {
        return new ModeusException(Reason.INVALID_RESPONSE, message);
    }
}
