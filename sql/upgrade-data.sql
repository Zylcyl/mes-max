-- =====================================================================
-- 增量主数据迁移脚本：每次启动都会执行，所有语句必须幂等（按业务编码判重）
-- 用于已有库升级时补齐新版本新增的主数据，避免必须删库重建
-- =====================================================================

-- 去毛刺清洗工位机台（WC06）：覆盖路线中的下料 / 去毛刺工序
INSERT INTO md_machine (
  mac_code, mac_name, mac_model, brand, cnc_type, work_center_id, workshop_id,
  axis_count, max_spindle_speed, travel_x, travel_y, travel_z, tool_magazine_capacity,
  controller_type, protocol, ip_addr, status, run_state, oee_target, purchase_date, remark
)
SELECT 'MC-013', '去毛刺清洗机1号', 'DB-600', '海天精工', '去毛刺清洗机', 6, 1,
  0, 0, 0, 0, 0, 0,
  'PLC', 'MQTT', '192.168.10.41', 'IDLE', 'IDLE', 70.00, '2022-05-10', '手工去毛刺 / 超声波清洗工位'
FROM (SELECT 1 AS x) AS t
WHERE NOT EXISTS (SELECT 1 FROM md_machine WHERE mac_code = 'MC-013');

-- 三坐标检测机台（WC07）：终检工序必须有机台才能排产与报工
INSERT INTO md_machine (
  mac_code, mac_name, mac_model, brand, cnc_type, work_center_id, workshop_id,
  axis_count, max_spindle_speed, travel_x, travel_y, travel_z, tool_magazine_capacity,
  controller_type, protocol, ip_addr, status, run_state, oee_target, purchase_date, remark
)
SELECT 'MC-014', '三坐标测量机1号', 'Global S', '海克斯康', '三坐标测量机', 7, 1,
  3, 0, 700, 600, 500, 0,
  'PC-DMIS', 'OPCUA', '192.168.10.42', 'IDLE', 'IDLE', 75.00, '2023-02-20', '终检 / 首件尺寸检测'
FROM (SELECT 1 AS x) AS t
WHERE NOT EXISTS (SELECT 1 FROM md_machine WHERE mac_code = 'MC-014');
