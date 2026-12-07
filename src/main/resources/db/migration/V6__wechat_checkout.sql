CREATE TABLE wechat_checkout (
  order_no VARCHAR(64) PRIMARY KEY REFERENCES rental_order(order_no),
  device_id VARCHAR(64) UNIQUE REFERENCES device(device_id),
  mch_id VARCHAR(32) NOT NULL,
  app_id VARCHAR(32) NOT NULL,
  payer_hash VARCHAR(64) NOT NULL,
  plan_id BIGINT NOT NULL,
  description VARCHAR(127) NOT NULL,
  expires_ts BIGINT NOT NULL,
  checked_ts BIGINT NOT NULL DEFAULT 0,
  activated_ts BIGINT,
  transaction_id VARCHAR(128) UNIQUE
);

CREATE TABLE wechat_guest_session (
  session_hash VARCHAR(64) PRIMARY KEY,
  oauth_state_hash VARCHAR(64),
  guest_token VARCHAR(48) NOT NULL,
  openid VARCHAR(128),
  expires_ts BIGINT NOT NULL
);

ALTER TABLE device ALTER COLUMN run_source RENAME TO legacy_run_source;
ALTER TABLE device ADD COLUMN run_source VARCHAR(12) NOT NULL DEFAULT 'manual'
  CHECK (run_source IN ('manual','trial','paid'));
UPDATE device SET run_source=legacy_run_source;
ALTER TABLE device DROP COLUMN legacy_run_source;

UPDATE system_settings SET guest_notice='请选择使用时长，或领取免费试用。'
WHERE guest_notice='选择免费试用，即可体验设备。支付功能暂未开通。';
