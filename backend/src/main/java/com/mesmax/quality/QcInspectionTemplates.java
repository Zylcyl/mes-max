package com.mesmax.quality;

import com.mesmax.entity.QcInspectionItem;
import com.mesmax.mapper.QcInspectionItemMapper;

import java.math.BigDecimal;

/**
 * 检验项模板：首件检验与终检自动建单时使用同一套常用量测项。
 *
 * <p>未录入实测值前结果一律为 {@code PENDING}，避免「不测量直接提交判定也全部合格」。
 */
public final class QcInspectionTemplates {

    private QcInspectionTemplates() {
    }

    private static final String[][] DEFAULT_ITEMS = {
            {"外圆直径", "DIM", "45.0000", "0.0250", "mm", "数显千分尺 0-25"},
            {"总长", "DIM", "120.0000", "0.1000", "mm", "游标卡尺 0-150"},
            {"端面跳动", "GEO", "0.0000", "0.0200", "mm", "三坐标测量机"},
            {"表面粗糙度 Ra", "SURFACE", "1.6000", "0.4000", "μm", "粗糙度仪"},
    };

    /** 为检验单写入默认检验项（待检状态）。 */
    public static void insertDefaultItems(QcInspectionItemMapper itemMapper, Long inspectionId) {
        for (String[] def : DEFAULT_ITEMS) {
            QcInspectionItem it = new QcInspectionItem();
            it.setInspectionId(inspectionId);
            it.setItemName(def[0]);
            it.setItemType(def[1]);
            it.setNominalValue(new BigDecimal(def[2]));
            BigDecimal tol = new BigDecimal(def[3]);
            it.setUpperTol(tol);
            it.setLowerTol(tol.negate());
            it.setUnit(def[4]);
            it.setGaugeUsed(def[5]);
            it.setResult("PENDING");
            itemMapper.insert(it);
        }
    }
}
