-- 【这个脚本在干嘛】
--   当生产者投递 Kafka 失败，或 DLT 消费者确认 MySQL 未落单时，
--   原子撤回 seckill.lua 做出的“预扣库存 + 记录已购用户”操作，防止少卖。
local voucherId = ARGV[1]
local userId = ARGV[2]

local stockKey = 'seckill:stock:' .. voucherId
local orderKey = 'seckill:order:' .. voucherId

-- 【核心幂等防线】先尝试从已购集合移除该用户：
--   - SREM 返回 1：说明用户确实曾预扣过且尚未回滚 -> 允许把库存 +1
--   - SREM 返回 0：说明已经被回滚过（或压根没预扣过）-> 直接返回 0，绝不多加库存！
-- 【不这么写踩什么坑】如果直接无条件 incrby +1，一旦发生重复回滚回调，库存凭空增加，直接酿成超卖！
if (redis.call('srem', orderKey, userId) == 1) then
	redis.call('incrby', stockKey, 1)
	return 1
end
return 0