package io.rentgate;

import com.wechat.pay.java.core.RSAPublicKeyConfig;
import com.wechat.pay.java.core.notification.NotificationParser;
import com.wechat.pay.java.core.notification.RequestParam;
import com.wechat.pay.java.service.payments.jsapi.JsapiServiceExtension;
import com.wechat.pay.java.service.payments.jsapi.model.Amount;
import com.wechat.pay.java.service.payments.jsapi.model.CloseOrderRequest;
import com.wechat.pay.java.service.payments.jsapi.model.Payer;
import com.wechat.pay.java.service.payments.jsapi.model.PrepayRequest;
import com.wechat.pay.java.service.payments.jsapi.model.QueryOrderByOutTradeNoRequest;
import com.wechat.pay.java.service.payments.model.Transaction;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

@Component
@ConditionalOnProperty(name="rent-gate.wechat.enabled", havingValue="true")
class WechatPay {
    private static final Logger LOG = LoggerFactory.getLogger(WechatPay.class);
    static final String NOTIFY = "/api/public/wechat/notify";
    static final String OAUTH_RETURN = "/api/public/wechat/oauth/return";
    private final JsapiServiceExtension jsapi;
    private final NotificationParser notifications;
    private final RestClient oauth;
    private final ObjectMapper json;
    final String appId;
    final String mchId;
    final URI origin;
    private final String appSecret;

    WechatPay(@Value("${rent-gate.wechat.mch-id}") String mchId,
              @Value("${rent-gate.wechat.app-id}") String appId,
              @Value("${rent-gate.wechat.app-secret}") String appSecret,
              @Value("${rent-gate.wechat.api-v3-key}") String apiV3Key,
              @Value("${rent-gate.wechat.merchant-serial}") String merchantSerial,
              @Value("${rent-gate.wechat.public-key-id}") String publicKeyId,
              @Value("${rent-gate.wechat.private-key-file}") String privateKeyFile,
              @Value("${rent-gate.wechat.public-key-file}") String publicKeyFile,
              @Value("${RENT_GATE_PUBLIC_BASE_URL:}") String publicBase, ObjectMapper json) {
        origin = URI.create(publicBase.replaceAll("/+$", ""));
        if (!"https".equals(origin.getScheme()) || origin.getHost() == null || !origin.getPath().isEmpty()
                || origin.getRawUserInfo() != null || origin.getRawQuery() != null || origin.getRawFragment() != null) {
            throw new IllegalArgumentException("WeChat Pay requires an HTTPS public origin");
        }
        if (!mchId.matches("[0-9]{1,32}") || !appId.matches("wx[a-zA-Z0-9]{16}") || appSecret.isBlank()
                || apiV3Key.getBytes(StandardCharsets.UTF_8).length != 32 || !merchantSerial.matches("[A-Fa-f0-9]+")
                || !publicKeyId.startsWith("PUB_KEY_ID_")) {
            throw new IllegalArgumentException("Incomplete or invalid WeChat Pay credentials");
        }
        this.mchId = mchId;
        this.appId = appId;
        this.appSecret = appSecret;
        this.json = json;
        var config = new RSAPublicKeyConfig.Builder().merchantId(mchId).privateKeyFromPath(privateKeyFile)
                .merchantSerialNumber(merchantSerial).publicKeyFromPath(publicKeyFile).publicKeyId(publicKeyId).apiV3Key(apiV3Key).build();
        jsapi = new JsapiServiceExtension.Builder().config(config).build();
        notifications = new NotificationParser(config);
        var requestFactory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        requestFactory.setReadTimeout(Duration.ofSeconds(8));
        oauth = RestClient.builder().requestFactory(requestFactory).build();
    }

    record Invocation(@JsonProperty("appId") String appId, @JsonProperty("timeStamp") String timeStamp,
                      @JsonProperty("nonceStr") String nonceStr, @JsonProperty("package") String packageValue,
                      @JsonProperty("signType") String signType, @JsonProperty("paySign") String paySign) {}

    URI authorize(String state) {
        return URI.create(UriComponentsBuilder.fromUriString("https://open.weixin.qq.com/connect/oauth2/authorize")
                .queryParam("appid", appId).queryParam("redirect_uri", "{callback}").queryParam("response_type", "code")
                .queryParam("scope", "snsapi_base").queryParam("state", state).fragment("wechat_redirect")
                .encode().buildAndExpand(origin.resolve(OAUTH_RETURN).toString()).toUriString());
    }

    String openid(String code) {
        return exchangeOpenid(oauth, json, appId, appSecret, code);
    }

    static String exchangeOpenid(RestClient oauth, ObjectMapper json, String appId, String appSecret, String code) {
        JsonNode response;
        try {
            // WeChat sends JSON for some OAuth responses with a text/plain media type.
            byte[] payload = oauth.get().uri("https://api.weixin.qq.com/sns/oauth2/access_token?appid={app}&secret={secret}&code={code}&grant_type=authorization_code",
                    appId, appSecret, code).retrieve().body(byte[].class);
            response = payload == null ? null : json.readTree(payload);
        } catch (RestClientException | IOException failure) {
            LOG.warn("WeChat OAuth response could not be read ({})", failure.getClass().getSimpleName());
            throw unavailable();
        }
        String openid = response == null ? "" : response.path("openid").asText("");
        if (openid.isBlank() || openid.length() > 128) {
            LOG.warn("WeChat OAuth response did not contain a valid OpenID (errcode={})", response == null ? 0 : response.path("errcode").asInt());
            throw unavailable();
        }
        return openid;
    }

    Invocation prepay(WechatOrders.Order order, String openid) {
        var body = new PrepayRequest();
        body.setAppid(order.appId());
        body.setMchid(order.mchId());
        body.setOutTradeNo(order.number());
        body.setDescription(order.description());
        body.setNotifyUrl(origin.resolve(NOTIFY).toString());
        body.setTimeExpire(DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.ofEpochSecond(order.expiresTs()).atOffset(ZoneOffset.ofHours(8))));
        var amount = new Amount();
        amount.setTotal(order.amount());
        amount.setCurrency("CNY");
        body.setAmount(amount);
        var payer = new Payer();
        payer.setOpenid(openid);
        body.setPayer(payer);
        var signed = jsapi.prepayWithRequestPayment(body);
        return new Invocation(signed.getAppId(), signed.getTimeStamp(), signed.getNonceStr(), signed.getPackageVal(), signed.getSignType(), signed.getPaySign());
    }

    Transaction verify(HttpHeaders headers, String body) {
        return notifications.parse(new RequestParam.Builder().serialNumber(headers.getFirst("Wechatpay-Serial"))
                .signature(headers.getFirst("Wechatpay-Signature")).timestamp(headers.getFirst("Wechatpay-Timestamp"))
                .nonce(headers.getFirst("Wechatpay-Nonce")).signType(headers.getFirst("Wechatpay-Signature-Type"))
                .body(body).build(), Transaction.class);
    }

    Transaction query(WechatOrders.Order order) {
        var query = new QueryOrderByOutTradeNoRequest();
        query.setMchid(order.mchId());
        query.setOutTradeNo(order.number());
        return jsapi.queryOrderByOutTradeNo(query);
    }

    void close(WechatOrders.Order order) {
        var close = new CloseOrderRequest();
        close.setMchid(order.mchId());
        close.setOutTradeNo(order.number());
        jsapi.closeOrder(close);
    }

    static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "微信支付暂时无法确认，请稍后再试");
    }
}
