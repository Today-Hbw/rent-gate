package io.rentgate;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class WechatOAuthTest {
    @Test
    void exchangesAnAuthorizationCodeWhenWechatLabelsJsonAsPlainText() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.weixin.qq.com/sns/oauth2/access_token?appid=test-app&secret=test-secret&code=test-code&grant_type=authorization_code"))
                .andRespond(withSuccess("{\"openid\":\"test-openid\"}", MediaType.TEXT_PLAIN));

        assertThat(WechatPay.exchangeOpenid(builder.build(), new ObjectMapper(), "test-app", "test-secret", "test-code"))
                .isEqualTo("test-openid");
        server.verify();
    }
}
