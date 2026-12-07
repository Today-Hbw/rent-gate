package io.rentgate;

import com.wechat.pay.java.service.payments.model.Transaction;
import com.wechat.pay.java.service.payments.model.TransactionAmount;
import com.wechat.pay.java.service.payments.model.TransactionPayer;
import java.time.Clock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties={"rent-gate.wechat.enabled=true","rent-gate.wechat.mch-id=12345"})
@AutoConfigureMockMvc
@Transactional
class WechatCheckoutTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired Clock clock;
    @Autowired DeviceService devices;
    @Autowired WechatOrders orders;
    @Autowired MockMvc mvc;
    @MockitoBean WechatPay pay;

    private long planId;
    private long secondPlanId;

    @BeforeEach
    void insertDevice() {
        long now=clock.instant().getEpochSecond();
        long provider=Db.insert(jdbc,"INSERT INTO sys_user(username,display_name,password_hash,role,created_ts) VALUES('wx-provider','服务商','unused','provider',?)",now);
        long owner=Db.insert(jdbc,"INSERT INTO sys_user(username,display_name,password_hash,role,provider_id,created_ts) VALUES('wx-owner','老板','unused','user',?,?)",provider,now);
        jdbc.update("INSERT INTO merchant(user_id,name,mch_type,wechat_mch_id) VALUES(?,'服务商','provider','12345')",provider);
        long merchant=Db.insert(jdbc,"INSERT INTO merchant(user_id,provider_id,name,mch_type) VALUES(?,?,'门店','user')",owner,provider);
        jdbc.update("INSERT INTO device(device_id,name,key_hash,created_ts,last_seen_ts,user_id,merchant_id,public_token) VALUES('wx-device','洗牌机',?,?,?,?,?,'wx-token')",
                DeviceService.hash("test-key"),now,now,owner,merchant);
        planId=Db.insert(jdbc,"INSERT INTO price_plan(user_id,device_type_id,name,duration_min,price) VALUES(?,1,'两分钟',2,0.01)",owner);
        secondPlanId=Db.insert(jdbc,"INSERT INTO price_plan(user_id,device_type_id,name,duration_min,price) VALUES(?,1,'三分钟',3,0.02)",owner);
    }

    @Test
    void validPaymentActivatesOnceOnDevicePoll() throws Exception {
        var order=devices.reserveWechat("wx-token",planId,"test-payer","12345","wx-app");
        assertThat(devices.reserveWechat("wx-token",planId,"test-payer","12345","wx-app").number()).isEqualTo(order.number());
        assertThatThrownBy(()->devices.reserveWechat("wx-token",secondPlanId,"other-payer","12345","wx-app")).isInstanceOf(ResponseStatusException.class);
        assertThat(devices.guest("wx-token").trialAvailable()).isFalse();
        assertThat(devices.poll("wx-device","test-key",false).action()).isEqualTo("off");

        when(pay.verify(any(),eq("invalid"))).thenThrow(new IllegalArgumentException());
        notify("invalid",400);
        assertThat(orders.reservation("wx-device").status()).isEqualTo("pending");

        when(pay.verify(any(),eq("wrong-amount"))).thenReturn(transaction(order.number(),2));
        notify("wrong-amount",409);
        assertThat(orders.reservation("wx-device").status()).isEqualTo("pending");

        when(pay.verify(any(),eq("success"))).thenReturn(transaction(order.number(),1));
        notify("success",204);
        assertThat(orders.reservation("wx-device").activatedTs()).isNull();
        assertThat(jdbc.queryForObject("SELECT expire_ts FROM device WHERE device_id='wx-device'",Long.class)).isZero();
        var poll=devices.poll("wx-device","test-key",false);
        assertThat(poll.action()).isEqualTo("on");
        assertThat(poll.remainingSeconds()).isEqualTo(120);
        notify("success",204);
        assertThat(devices.poll("wx-device","test-key",true).expireTs()).isEqualTo(poll.expireTs());
        assertThat(orders.forGuest("wx-token","test-payer").activatedTs()).isNotNull();
        assertThat(orders.forGuest("wx-token","other-payer")).isNull();
    }

    @Test
    void onlyMatchedProviderCanAcceptPayments() {
        jdbc.update("UPDATE merchant SET wechat_mch_id='99999' WHERE mch_type='provider' AND wechat_mch_id='12345'");
        assertThat(devices.guest("wx-token").paymentEnabled()).isFalse();
        assertThatThrownBy(()->devices.reserveWechat("wx-token",planId,"test-payer","12345","wx-app"))
                .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void expiredBrowserAuthorizationReturnsReadableUtf8() throws Exception {
        mvc.perform(get(WechatPay.OAUTH_RETURN))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType("text/plain;charset=UTF-8"))
                .andExpect(content().string("微信网页授权已失效。请用微信重新扫设备码，再点击微信支付。"));
    }

    private void notify(String body,int expectedStatus) throws Exception {
        mvc.perform(post(WechatPay.NOTIFY).header("Wechatpay-Timestamp",clock.instant().getEpochSecond()).content(body))
                .andExpect(status().is(expectedStatus));
    }

    private static Transaction transaction(String orderNo,int total) {
        var payment=new Transaction();
        payment.setOutTradeNo(orderNo);
        payment.setMchid("12345");
        payment.setAppid("wx-app");
        payment.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        payment.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        payment.setTransactionId("wechat-transaction");
        var payer=new TransactionPayer();
        payer.setOpenid("test-payer");
        payment.setPayer(payer);
        var amount=new TransactionAmount();
        amount.setTotal(total);
        amount.setCurrency("CNY");
        payment.setAmount(amount);
        return payment;
    }
}
