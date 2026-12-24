-- MySQL 8.4，表建好后由管理员审查并执行一次。
-- 已有同等索引时跳过相应语句。
CREATE INDEX idx_account_rank ON accounts(points DESC, name DESC);
CREATE INDEX idx_player_recent ON battles(name, id DESC);
