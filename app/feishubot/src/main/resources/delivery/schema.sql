CREATE TABLE IF NOT EXISTS delivery_records (
  request_id VARCHAR(128) COLLATE utf8mb4_0900_bin NOT NULL COMMENT '全局业务流水号（幂等键，首次内部UUID生成）',
  business_id VARCHAR(128) COLLATE utf8mb4_0900_bin NOT NULL COMMENT '业务单号',
  step_no INT NOT NULL COMMENT '业务步骤序号',
  action_type VARCHAR(100) NOT NULL COMMENT '动作类型',
  channel VARCHAR(100) NOT NULL COMMENT '投递渠道标识',
  request_params TEXT NOT NULL COMMENT '请求参数（序列化文本）',
  response_result TEXT NULL COMMENT '渠道响应结果（历史响应）',
  status VARCHAR(24) NOT NULL COMMENT '状态：IN_FLIGHT/SUCCESS/FAILED/RETRYABLE/UNKNOWN/MANUAL',
  attempts INT NOT NULL COMMENT '发送前登记的次数，包含登记后未发出的尝试',
  last_error VARCHAR(1000) NULL COMMENT '最近一次错误（IO异常仅保存类别，最长1000字符）',
  created_time DATETIME(3) NOT NULL COMMENT '创建时间(UTC)',
  updated_time DATETIME(3) NOT NULL COMMENT '更新时间(UTC)',
  PRIMARY KEY (request_id),
  UNIQUE KEY uk_business_step (business_id, step_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='外部投递记录';
