-- 실험용 로컬 DB. 계정 값은 로컬 컨테이너 전용 더미다.
CREATE DATABASE IF NOT EXISTS metering;
CREATE USER IF NOT EXISTS 'lab'@'%' IDENTIFIED BY 'lab';
GRANT ALL ON metering.* TO 'lab'@'%';
USE metering;

-- 원본 테이블: 수집이 Prometheus 에서 읽은 표본. 시각은 epoch 초
CREATE TABLE raw_usage (
  id           BIGINT AUTO_INCREMENT PRIMARY KEY,
  namespace    VARCHAR(64)  NOT NULL,
  pod          VARCHAR(128) NOT NULL,
  unit_id      VARCHAR(64)  NOT NULL,
  sampled_at BIGINT       NOT NULL,
  amount       DOUBLE       NOT NULL,
  KEY idx_sampled (sampled_at)
) ENGINE=InnoDB;

CREATE TABLE collect_status (
  name          VARCHAR(32) PRIMARY KEY,
  collected_end BIGINT NOT NULL
) ENGINE=InnoDB;

CREATE TABLE interval_status (
  name     VARCHAR(32) PRIMARY KEY,
  last_end BIGINT NOT NULL
) ENGINE=InnoDB;

CREATE TABLE usage_interval (
  pod            VARCHAR(128) NOT NULL,
  interval_start BIGINT       NOT NULL,
  sample_count   INT          NOT NULL,
  usage_sum        DOUBLE       NOT NULL,
  PRIMARY KEY (interval_start, pod)
) ENGINE=InnoDB;

CREATE TABLE usage_daily (
  pod          VARCHAR(128) NOT NULL,
  day          BIGINT       NOT NULL,
  sample_count INT          NOT NULL,
  usage_sum      DOUBLE       NOT NULL,
  PRIMARY KEY (day, pod)
) ENGINE=InnoDB;

CREATE TABLE job_run (
  id     BIGINT AUTO_INCREMENT PRIMARY KEY,
  job    VARCHAR(16) NOT NULL,
  at     BIGINT      NOT NULL,
  status VARCHAR(8)  NOT NULL,
  note   VARCHAR(255)
) ENGINE=InnoDB;
