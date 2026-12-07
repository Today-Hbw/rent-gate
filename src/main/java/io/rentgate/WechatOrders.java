package io.rentgate;

import com.wechat.pay.java.service.payments.model.Transaction;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
class WechatOrders {
    private static final String ORDER = "SELECT r.*, w.mch_id, w.app_id, w.payer_hash, w.plan_id, w.description, "
            + "w.expires_ts, w.activated_ts FROM rental_order r JOIN wechat_checkout w ON r.order_no=w.order_no";
    static final long VALID_SECONDS = 300;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final boolean enabled;
    private final String merchantId;

    WechatOrders(JdbcTemplate jdbc, Clock clock, @Value("${rent-gate.wechat.enabled:false}") boolean enabled,
                 @Value("${rent-gate.wechat.mch-id:}") String merchantId) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.enabled = enabled;
        this.merchantId = merchantId;
    }

    record Order(String number, String deviceId, String mchId, String appId, String payerHash, long planId,
                 String description, int amount, int duration, long expiresTs, String status,
                 String transactionId, Long activatedTs) {}

    boolean accepts(Long providerId) {
        return enabled && providerId != null && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM merchant WHERE user_id=? AND mch_type='provider' AND wechat_mch_id=?)
                """, Boolean.class, providerId, merchantId));
    }

    Order reservation(String deviceId) {
        return read("w.device_id=?", deviceId);
    }

    void requireUnreserved(String deviceId) {
        if (reservation(deviceId) != null) throw Db.conflict("设备有待确认或待启用的微信订单");
    }

    Order create(String deviceId, String deviceName, long ownerId, Long merchantId, ManagementService.PublicPlan plan,
                 String mchId, String appId, String payerHash) {
        String orderNo = UUID.randomUUID().toString().replace("-", "");
        long now = clock.instant().getEpochSecond();
        jdbc.update("""
                INSERT INTO rental_order(order_no,device_id,device_name,user_id,merchant_id,duration_min,amount,pay_channel,status,created_ts)
                VALUES(?,?,?,?,?,?,?,'wechat','pending',?)
                """, orderNo, deviceId, deviceName, ownerId, merchantId, plan.durationMin(), plan.price(), now);
        jdbc.update("""
                INSERT INTO wechat_checkout(order_no,device_id,mch_id,app_id,payer_hash,plan_id,description,expires_ts)
                VALUES(?,?,?,?,?,?,?,?)
                """, orderNo, deviceId, mchId, appId, payerHash, plan.id(), "设备租赁 " + plan.durationMin() + " 分钟", now + VALID_SECONDS);
        return read("r.order_no=?", orderNo);
    }

    Order forGuest(String guestToken, String openid) {
        if (openid == null) return null;
        return read("""
                w.payer_hash=? AND EXISTS (SELECT 1 FROM device d WHERE d.device_id=r.device_id AND d.public_token=?)
                ORDER BY CASE WHEN w.device_id IS NULL THEN 1 ELSE 0 END,r.created_ts DESC,r.order_no DESC LIMIT 1
                """, DeviceService.hash(openid), guestToken);
    }

    Order forGuest(String guestToken, String openid, String orderNo) {
        return read("""
                r.order_no=? AND w.payer_hash=? AND EXISTS
                (SELECT 1 FROM device d WHERE d.device_id=r.device_id AND d.public_token=?)
                """, orderNo, DeviceService.hash(openid), guestToken);
    }

    List<String> due(long now) {
        return jdbc.queryForList("""
                SELECT w.order_no FROM wechat_checkout w JOIN rental_order r ON r.order_no=w.order_no
                WHERE r.status='pending' AND w.checked_ts<=? ORDER BY w.checked_ts,w.order_no LIMIT 20
                """, String.class, now - 8);
    }

    Order check(String orderNo, long now) {
        jdbc.update("UPDATE wechat_checkout SET checked_ts=? WHERE order_no=?", now, orderNo);
        return read("r.order_no=?", orderNo);
    }

    @Transactional
    public void confirm(Transaction payment) {
        Order order = lock(payment.getOutTradeNo());
        if (payment.getTradeState() != Transaction.TradeStateEnum.SUCCESS || payment.getTradeType() != Transaction.TradeTypeEnum.JSAPI
                || !order.mchId.equals(payment.getMchid()) || !order.appId.equals(payment.getAppid())
                || payment.getPayer() == null || payment.getPayer().getOpenid() == null
                || !order.payerHash.equals(DeviceService.hash(payment.getPayer().getOpenid()))
                || payment.getAmount() == null || !Objects.equals(order.amount, payment.getAmount().getTotal())
                || !"CNY".equals(payment.getAmount().getCurrency())
                || payment.getTransactionId() == null || payment.getTransactionId().isBlank()) {
            throw Db.conflict("微信支付结果与租赁订单不匹配");
        }
        if (order.status.equals("paid") && payment.getTransactionId().equals(order.transactionId)) return;
        if (!order.status.equals("pending")) throw Db.conflict("订单状态已变化，请核对收款记录");
        jdbc.update("UPDATE wechat_checkout SET transaction_id=? WHERE order_no=?", payment.getTransactionId(), order.number);
        jdbc.update("UPDATE rental_order SET status='paid',pay_transaction_id=? WHERE order_no=?", payment.getTransactionId(), order.number);
    }

    @Transactional
    public void close(String orderNo) {
        finishWithoutActivation(orderNo,"closed");
    }

    @Transactional
    public void recordRefund(String orderNo) {
        finishWithoutActivation(orderNo,"refunded");
    }

    private void finishWithoutActivation(String orderNo, String status) {
        Order order = lock(orderNo);
        if (!order.status.equals("pending")) return;
        jdbc.update("UPDATE rental_order SET status=? WHERE order_no=?", status, orderNo);
        jdbc.update("UPDATE wechat_checkout SET device_id=NULL WHERE order_no=?", orderNo);
    }

    long activateOnPoll(String deviceId, long now, long currentExpiry) {
        Order order = reservation(deviceId);
        if (order == null || !order.status.equals("paid") || currentExpiry > now) return currentExpiry;
        long expiry = now + order.duration * 60L;
        jdbc.update("UPDATE device SET status='on',expire_ts=?,run_source='paid' WHERE device_id=?", expiry, deviceId);
        jdbc.update("UPDATE wechat_checkout SET activated_ts=?,device_id=NULL WHERE order_no=?", now, order.number);
        return expiry;
    }

    private Order lock(String orderNo) {
        Order order = read("r.order_no=?", orderNo);
        if (order == null) throw Db.missing();
        jdbc.queryForObject("SELECT device_id FROM device WHERE device_id=? FOR UPDATE", String.class, order.deviceId);
        return read("r.order_no=?", orderNo);
    }

    private Order read(String where, Object... params) {
        return jdbc.query(ORDER + " WHERE " + where, (row, idx) -> new Order(
                row.getString("order_no"), row.getString("device_id"), row.getString("mch_id"), row.getString("app_id"),
                row.getString("payer_hash"), row.getLong("plan_id"), row.getString("description"),
                row.getBigDecimal("amount").movePointRight(2).intValueExact(), row.getInt("duration_min"), row.getLong("expires_ts"),
                row.getString("status"), row.getString("pay_transaction_id"), row.getObject("activated_ts", Long.class)), params)
                .stream().findFirst().orElse(null);
    }
}
