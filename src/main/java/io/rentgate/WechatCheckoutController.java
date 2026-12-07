package io.rentgate;

import com.wechat.pay.java.core.exception.ServiceException;
import com.wechat.pay.java.core.exception.WechatPayException;
import com.wechat.pay.java.service.payments.model.Transaction;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ConditionalOnProperty(name="rent-gate.wechat.enabled", havingValue="true")
class WechatCheckoutController {
    private static final Logger LOG = LoggerFactory.getLogger(WechatCheckoutController.class);
    private static final String COOKIE = "__Host-rent-gate-wx";
    private static final String GUEST_PATH = "/api/public/devices/{token}/wechat";
    private final WechatPay pay;
    private final WechatOrders orders;
    private final DeviceService devices;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    WechatCheckoutController(WechatPay pay, WechatOrders orders, DeviceService devices, JdbcTemplate jdbc, Clock clock) {
        this.pay = pay;
        this.orders = orders;
        this.devices = devices;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    record CheckoutRequest(@Min(1) long planId) {}
    record CancelRequest(@NotNull @Pattern(regexp="[a-f0-9]{32}") String orderNo) {}
    record Checkout(String orderNo,long planId,String status,long expiresTs,Long activatedTs,WechatPay.Invocation invocation) {
        static Checkout from(WechatOrders.Order order,WechatPay.Invocation invocation) {
            return new Checkout(order.number(),order.planId(),order.status(),order.expiresTs(),order.activatedTs(),invocation);
        }
    }

    @GetMapping(GUEST_PATH + "/auth")
    ResponseEntity<Void> authorize(@PathVariable String token,HttpServletRequest request) {
        if (!token.matches("[A-Za-z0-9_-]{1,48}") || !devices.guest(token).paymentEnabled()) throw Db.missing();
        URI ownAuthorization = pay.origin.resolve("/api/public/devices/" + token + "/wechat/auth");
        if (!pay.origin.getHost().equalsIgnoreCase(request.getServerName())) return redirect(ownAuthorization).build();
        String session = UUID.randomUUID().toString();
        String state = UUID.randomUUID().toString().replace("-", "");
        jdbc.update("INSERT INTO wechat_guest_session(session_hash,oauth_state_hash,guest_token,expires_ts) VALUES(?,?,?,?)",
                DeviceService.hash(session), DeviceService.hash(state), token, now() + 300);
        return redirect(pay.authorize(state)).header(HttpHeaders.SET_COOKIE, cookie(session)).build();
    }

    @GetMapping(WechatPay.OAUTH_RETURN)
    ResponseEntity<?> oauthReturn(@RequestParam(required=false) String code,@RequestParam(required=false) String state,
                                  @CookieValue(name=COOKIE,required=false) String session) {
        if (session == null || session.length() != 36 || code == null || code.isBlank() || code.length() > 256
                || state == null || !state.matches("[a-f0-9]{32}")) return expiredAuthorization();
        String sessionHash = DeviceService.hash(session);
        int used = jdbc.update("""
                UPDATE wechat_guest_session SET oauth_state_hash=NULL
                WHERE session_hash=? AND oauth_state_hash=? AND expires_ts>?
                """, sessionHash, DeviceService.hash(state), now());
        if (used != 1) return expiredAuthorization();
        String token = jdbc.queryForObject("SELECT guest_token FROM wechat_guest_session WHERE session_hash=?",String.class,sessionHash);
        URI returnPage = pay.origin.resolve(PageController.RENTAL_PAGE_PREFIX + token);
        String openid;
        try {
            openid = pay.openid(code);
        } catch (ResponseStatusException failure) {
            jdbc.update("DELETE FROM wechat_guest_session WHERE session_hash=? AND openid IS NULL",sessionHash);
            return redirect(URI.create(returnPage + "?wechat_error=oauth")).build();
        }
        // Rotate the identifier so the OAuth state cookie cannot be reused as a checkout session.
        String authenticated = UUID.randomUUID().toString();
        jdbc.update("UPDATE wechat_guest_session SET session_hash=?,openid=?,expires_ts=? WHERE session_hash=?",
                DeviceService.hash(authenticated),openid,now()+86400,sessionHash);
        return redirect(returnPage).header(HttpHeaders.SET_COOKIE,cookie(authenticated)).build();
    }

    @PostMapping(GUEST_PATH + "/checkout")
    ResponseEntity<Checkout> prepay(@PathVariable String token,@RequestBody @Valid CheckoutRequest request,
                                    @CookieValue(name=COOKIE,required=false) String session) {
        String openid = requireOpenid(session);
        WechatOrders.Order order = devices.reserveWechat(token,request.planId,openid,pay.mchId,pay.appId);
        if (!order.status().equals("pending") || order.expiresTs() < now()+75) return checkout(order,null);
        try {
            return checkout(order,pay.prepay(order,openid));
        } catch (ServiceException failure) {
            if (failure.getHttpStatusCode() == 400 && "ORDERPAID".equals(failure.getErrorCode())) return checkout(order,null);
            LOG.warn("WeChat prepay failed for {} with HTTP {} ({})",order.number(),failure.getHttpStatusCode(),failure.getErrorCode());
            throw WechatPay.unavailable();
        } catch (WechatPayException failure) {
            LOG.warn("WeChat prepay could not be confirmed for {} ({})",order.number(),failure.getClass().getSimpleName());
            throw WechatPay.unavailable();
        }
    }

    @GetMapping(GUEST_PATH + "/checkout")
    ResponseEntity<Checkout> status(@PathVariable String token,@CookieValue(name=COOKIE,required=false) String session) {
        return checkout(orders.forGuest(token,openid(session)),null);
    }

    @PostMapping(GUEST_PATH + "/cancel")
    ResponseEntity<Checkout> cancel(@PathVariable String token,@RequestBody @Valid CancelRequest request,
                                    @CookieValue(name=COOKIE,required=false) String session) {
        String openid = requireOpenid(session);
        var order = orders.forGuest(token,openid,request.orderNo);
        if (order == null) throw Db.missing();
        if (order.status().equals("pending")) {
            try { reconcile(order,true); }
            catch (WechatPayException failure) { throw WechatPay.unavailable(); }
        }
        return checkout(orders.forGuest(token,openid,request.orderNo),null);
    }

    @PostMapping(WechatPay.NOTIFY)
    ResponseEntity<?> notify(@RequestHeader HttpHeaders headers,@RequestBody String body) {
        Transaction payment;
        try {
            long timestamp = Long.parseLong(headers.getFirst("Wechatpay-Timestamp"));
            if (timestamp < now()-300 || timestamp > now()+300) throw Db.bad("通知已过期");
            payment = pay.verify(headers,body);
        } catch (RuntimeException invalid) {
            return ResponseEntity.badRequest().body(Map.of("code","FAIL","message","Invalid WeChat payment notification"));
        }
        try { orders.confirm(payment); }
        catch (ResponseStatusException conflict) {
            LOG.warn("WeChat payment notification could not be applied ({})",conflict.getStatusCode());
            return ResponseEntity.status(conflict.getStatusCode()).body(Map.of("code","FAIL","message","Payment notification does not match an order"));
        }
        return ResponseEntity.noContent().build();
    }

    @Scheduled(fixedDelay=8000)
    void reconcilePending() {
        long now = now();
        jdbc.update("DELETE FROM wechat_guest_session WHERE expires_ts<=?",now);
        for (String orderNo : orders.due(now)) {
            var order = orders.check(orderNo,now);
            if (order == null || !order.status().equals("pending")) continue;
            try { reconcile(order,order.expiresTs()<=now); }
            catch (RuntimeException failure) {
                LOG.warn("WeChat order {} still needs reconciliation ({})",orderNo,failure.getClass().getSimpleName());
            }
        }
    }

    private void reconcile(WechatOrders.Order order,boolean close) {
        Transaction transaction;
        try { transaction = pay.query(order); }
        catch (ServiceException failure) {
            if (!"ORDER_NOT_EXIST".equals(failure.getErrorCode())) throw failure;
            if (order.expiresTs()+30 <= now()) orders.close(order.number());
            return;
        }
        if (!order.number().equals(transaction.getOutTradeNo()) || !order.mchId().equals(transaction.getMchid())
                || !order.appId().equals(transaction.getAppid())) throw Db.conflict("微信查单结果与租赁订单不匹配");
        switch (transaction.getTradeState()) {
            case SUCCESS -> orders.confirm(transaction);
            case CLOSED, REVOKED -> orders.close(order.number());
            case REFUND -> orders.recordRefund(order.number());
            case NOTPAY -> {
                if (close) {
                    pay.close(order);
                    orders.close(order.number());
                }
            }
            default -> { }
        }
    }

    private long now() { return clock.instant().getEpochSecond(); }

    private String openid(String session) {
        if (session == null || session.length() != 36) return null;
        return jdbc.queryForList("SELECT openid FROM wechat_guest_session WHERE session_hash=? AND expires_ts>? AND openid IS NOT NULL",
                String.class,DeviceService.hash(session),now()).stream().findFirst().orElse(null);
    }

    private String requireOpenid(String session) {
        String openid = openid(session);
        if (openid == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"请先完成微信网页授权");
        return openid;
    }

    private static String cookie(String session) {
        return ResponseCookie.from(COOKIE,session).path("/").secure(true).httpOnly(true).sameSite("Lax").maxAge(Duration.ofDays(1)).build().toString();
    }

    private static ResponseEntity.BodyBuilder redirect(URI destination) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(destination).cacheControl(CacheControl.noStore());
    }

    private static ResponseEntity<String> expiredAuthorization() {
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
                .contentType(new MediaType("text","plain",StandardCharsets.UTF_8))
                .body("微信网页授权已失效。请用微信重新扫设备码，再点击微信支付。");
    }

    private static ResponseEntity<Checkout> checkout(WechatOrders.Order order,WechatPay.Invocation invocation) {
        if (order == null) return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Checkout.from(order,invocation));
    }
}
