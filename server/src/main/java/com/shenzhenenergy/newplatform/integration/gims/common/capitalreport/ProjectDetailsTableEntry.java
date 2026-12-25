package com.shenzhenenergy.newplatform.integration.gims.common.capitalreport;

import java.math.BigDecimal;
import java.time.ZonedDateTime;

/**
 * 项目科目明细记录；字段注释与投资发展平台 `DwdCwAstanaProjDetailDfTestEntity` 保持一致。
 * 渲染弹窗时会隐藏组织、项目和科目定位字段，其余字段按本注释展示。
 */
public record ProjectDetailsTableEntry(
        Long id,
        String easFactoryCode,
        String factoryName,
        String factoryFullName,
        String projCode,
        String projName,
        String subjCode,
        String subjName,
        String vyear,
        Long period,
        ZonedDateTime bookDate,
        String voucherNo,
        String voucherStatus,
        String mainSum,
        String entrySum,
        Long entryCnt,
        String srcType,
        String srcTypename,
        String auxLine,
        ZonedDateTime auxBizDate,
        String auxRef,
        String vendCode,
        String vendor,
        String custCode,
        String cust,
        String ccCode,
        String costCenter,
        String btypeCode,
        String btype,
        ZonedDateTime sealTime,
        String dcFlag,
        String balDir,
        String subjType,
        BigDecimal entryAmtBase,
        BigDecimal entryAmtOrig,
        BigDecimal auxAmtBase,
        BigDecimal auxAmtOrig) {
}
