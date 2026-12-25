#!/usr/bin/env python3
"""投资测算固定入口：年末现金流、NPV、可证唯一的 IRR 与插值回收期。"""

import json
import math
import sys
from decimal import Decimal, localcontext


def _number(value, name):
    """读取同一金额单位下的有限数字，拒绝布尔值与数字字符串。"""
    if isinstance(value, bool) or not isinstance(value, Decimal) or not value.is_finite():
        raise ValueError(f"{name} 必须为有限数字，不能为布尔值或数字字符串")
    return value


def _reject_constant(value):
    """拒绝 JSON 标准不支持的 NaN 与 Infinity 字面量。"""
    raise ValueError("输入不能包含 NaN 或 Infinity")


def _json_ready(value):
    """将有限 Decimal 转为标准 JSON 数字，避免无穷和下溢假零。"""
    if isinstance(value, Decimal):
        result = float(value)
        if not math.isfinite(result) or (value != 0 and result == 0):
            raise ValueError("计算结果超出 JSON 数值表示范围，请调整金额单位或参数")
        return result
    if isinstance(value, dict):
        return {key: _json_ready(item) for key, item in value.items()}
    if isinstance(value, list):
        return [_json_ready(item) for item in value]
    return value


def _payback(cash_flows):
    """按累计现金流首次由负转非负的年份线性插值；未回收返回空值。"""
    cumulative = cash_flows[0]
    for year, cash in enumerate(cash_flows[1:], 1):
        previous = cumulative
        cumulative += cash
        if previous < 0 <= cumulative:
            return Decimal(year - 1) + (-previous) / cash
    return None


def _irr(cash_flows):
    """仅在现金流一次变号、可证唯一正折现因子时求 IRR；多次变号不报告单一值。"""
    nonzero = [value for value in cash_flows if value != 0]
    changes = sum((left < 0) != (right < 0) for left, right in zip(nonzero, nonzero[1:]))
    if changes == 0:
        return None, "现金流没有正向回流，在 r > -1 范围内不存在 IRR"
    if changes > 1:
        return None, "现金流多次变号，可能无解或有多个 IRR；未报告单一 IRR"

    # 令 q=1/(1+r)>0，NPV 成为一次变号多项式；笛卡尔符号法则与两端异号证明正根唯一。
    # 在 x=ln(1+r) 空间二分，并先缩放指数项，避免接近 -100% 利率时直接幂运算溢出。
    terms = [(year, 1 if cash > 0 else -1, float(abs(cash).ln()))
             for year, cash in enumerate(cash_flows) if cash != 0]

    def normalized_npv(log_rate):
        """只保留 NPV 的符号，正缩放不改变零点。"""
        exponents = [(sign, log_cash - year * log_rate) for year, sign, log_cash in terms]
        largest = max(exponent for _, exponent in exponents)
        return math.fsum(sign * math.exp(exponent - largest) for sign, exponent in exponents)

    lower, upper = -1.0, 1.0
    while normalized_npv(lower) < 0:
        lower *= 2
    while normalized_npv(upper) > 0:
        upper *= 2
    for _ in range(200):
        middle = (lower + upper) / 2
        value = normalized_npv(middle)
        if value == 0:
            lower = upper = middle
            break
        if value > 0:
            lower = middle
        else:
            upper = middle
    try:
        rate = math.expm1((lower + upper) / 2)
    except OverflowError:
        rate = math.inf
    if not math.isfinite(rate) or rate <= -1:
        return None, "IRR 唯一解超出可表示的 r > -1 数值范围，未报告数值"
    return rate, "现金流仅一次变号；正折现因子唯一，按年末现金流求得 IRR"


def main():
    """接收初始投资、年度净现金流与折现率，输出同单位测算结果和逐年明细。"""
    try:
        if len(sys.argv) != 2:
            raise ValueError("请在 argv[1] 传入一个 JSON 参数对象")
        arguments = json.loads(sys.argv[1], parse_float=Decimal, parse_int=Decimal,
                               parse_constant=_reject_constant)
        if not isinstance(arguments, dict):
            raise ValueError("参数必须为 JSON 对象")
        initial = _number(arguments.get("initial_investment"), "initial_investment")
        rate = _number(arguments.get("discount_rate"), "discount_rate")
        salvage = _number(arguments.get("salvage_value", Decimal(0)), "salvage_value")
        annual = arguments.get("annual_cash_flows")
        if initial <= 0:
            raise ValueError("initial_investment 必须大于 0")
        if rate <= -1:
            raise ValueError("discount_rate 必须大于 -1，且以小数表示，如 0.08")
        if not isinstance(annual, list) or not annual:
            raise ValueError("annual_cash_flows 必须为非空数字数组")
        annual = [_number(value, f"annual_cash_flows[{index}]") for index, value in enumerate(annual)]
        unit = arguments.get("unit", "万元")
        if not isinstance(unit, str) or not unit.strip():
            raise ValueError("unit 必须为非空金额单位文字")
        with localcontext() as context:
            context.prec = 50
            cash_flows = [-initial] + annual[:]
            cash_flows[-1] += salvage
            table = []
            discounted = []
            cumulative = Decimal(0)
            cumulative_discounted = Decimal(0)
            for year, cash in enumerate(cash_flows):
                # 初始投入在第 0 期；各年度净现金流在年末发生，残值仅加在最后一年。
                factor = Decimal(1) / ((Decimal(1) + rate) ** year)
                present = cash * factor
                cumulative += cash
                cumulative_discounted += present
                discounted.append(present)
                table.append({"year": year, "operating_cash_flow": annual[year - 1] if year else Decimal(0),
                              "salvage_value": salvage if year == len(annual) else Decimal(0),
                              "net_cash_flow": cash, "discount_factor": factor,
                              "discounted_cash_flow": present, "cumulative_cash_flow": cumulative,
                              "cumulative_discounted_cash_flow": cumulative_discounted})
            irr, irr_reason = _irr(cash_flows)
            result = {"unit": unit, "initial_investment": initial, "discount_rate": rate,
                      "salvage_value": salvage, "period_years": len(annual),
                      "npv": cumulative_discounted, "irr": irr,
                      "irr_percent": None if irr is None else irr * 100,
                      "irr_reason": irr_reason, "simple_payback_years": _payback(cash_flows),
                      "discounted_payback_years": _payback(discounted),
                      "total_net_cashflow": cumulative, "cash_flow_table": table,
                      "assumptions": ["全部金额使用相同单位；工具不换汇，也不推断税费、通胀或融资现金流",
                                      "第 0 期为负初始投资；年度现金流为各年年末净现金流，末期额外加残值",
                                      "discount_rate 和 irr 使用小数利率；irr_percent 使用百分数",
                                      "回收期按累计现金流首次从负转非负进行年内线性插值，是估计年数而非精确日期",
                                      "回收后若出现现金流反转，首次回收期不变，应结合逐年累计值判断",
                                      "未回收的回收期为 null；现金流多次变号时不报告单一 IRR"]}
        print(json.dumps(_json_ready(result), ensure_ascii=False, allow_nan=False, separators=(",", ":")))
        return 0
    except (ValueError, ArithmeticError) as error:
        print(f"参数或计算错误：{error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
