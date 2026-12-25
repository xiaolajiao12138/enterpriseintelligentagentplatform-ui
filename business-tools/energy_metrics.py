#!/usr/bin/env python3
"""能源指标固定计算入口：只接收 argv[1] JSON，不访问文件或网络。"""

import json
import math
import sys
from decimal import Decimal, localcontext


def _number(arguments, name, default=None, positive=False):
    """读取有限数字；能源量非负，作为分母的容量与时长须大于零。"""
    value = arguments.get(name, default)
    if isinstance(value, bool) or not isinstance(value, Decimal) or not value.is_finite():
        raise ValueError(f"{name} 必须为有限数字，不能为布尔值或数字字符串")
    if value < 0 or (positive and value == 0):
        raise ValueError(f"{name} 必须{'大于' if positive else '大于或等于'} 0")
    return value


def _reject_constant(value):
    """拒绝 JSON 标准不支持的 NaN 与 Infinity 字面量。"""
    raise ValueError("输入不能包含 NaN 或 Infinity")


def _json_ready(value):
    """输出标准 JSON 数字，超出数值表示范围时明确失败而非返回无穷或假零。"""
    if isinstance(value, Decimal):
        result = float(value)
        if not math.isfinite(result) or (value != 0 and result == 0):
            raise ValueError("计算结果超出 JSON 数值表示范围，请调整输入单位或数值")
        return result
    if isinstance(value, dict):
        return {key: _json_ready(item) for key, item in value.items()}
    return value


def main():
    """按 operation 计算能源指标；成功输出一个 JSON 对象，输入或计算错误退出 2。"""
    try:
        if len(sys.argv) != 2:
            raise ValueError("请在 argv[1] 传入一个 JSON 参数对象")
        arguments = json.loads(sys.argv[1], parse_float=Decimal, parse_int=Decimal,
                               parse_constant=_reject_constant)
        if not isinstance(arguments, dict):
            raise ValueError("参数必须为 JSON 对象")
        operation = arguments.get("operation")
        with localcontext() as context:
            context.prec = 50
            if operation == "generation":
                capacity = _number(arguments, "capacity_mw")
                hours = _number(arguments, "utilization_hours")
                # MW × h = MWh；千瓦时由同一结果换算，避免两种单位口径不一致。
                generation = capacity * hours
                result = {"operation": operation, "capacity_mw": capacity,
                          "utilization_hours": hours, "generation_mwh": generation,
                          "generation_kwh": generation * 1000}
            elif operation == "capacity_factor":
                capacity = _number(arguments, "capacity_mw", positive=True)
                generation = _number(arguments, "generation_mwh")
                hours = _number(arguments, "period_hours", Decimal(8760), positive=True)
                # 容量因子按给定期间计算；不把超过 100% 的输入结果截断或伪装成正常值。
                factor = generation / (capacity * hours)
                result = {"operation": operation, "capacity_mw": capacity,
                          "generation_mwh": generation, "period_hours": hours,
                          "period_hours_source": "provided" if "period_hours" in arguments else "default_8760",
                          "capacity_factor": factor, "capacity_factor_percent": factor * 100}
            elif operation == "emissions":
                electricity = _number(arguments, "electricity_mwh")
                factor = _number(arguments, "emission_factor_tco2_per_mwh")
                result = {"operation": operation, "electricity_mwh": electricity,
                          "emission_factor_tco2_per_mwh": factor,
                          "emissions_tco2": electricity * factor,
                          "assumption": "按用户明确提供的排放因子计算，工具不提供或推断因子来源"}
            elif operation == "convert":
                amount = _number(arguments, "amount")
                # 各单位统一为焦耳：1 kWh = 3.6 MJ；仅支持能量单位，不把功率当作能量。
                joules = {"kWh": Decimal(3600000), "MWh": Decimal(3600000000),
                          "GWh": Decimal(3600000000000), "MJ": Decimal(1000000),
                          "GJ": Decimal(1000000000)}
                source, target = arguments.get("from_unit"), arguments.get("to_unit")
                if not isinstance(source, str) or not isinstance(target, str) or source not in joules or target not in joules:
                    raise ValueError("from_unit 和 to_unit 仅支持 kWh、MWh、GWh、MJ、GJ")
                result = {"operation": operation, "amount": amount, "from_unit": source,
                          "to_unit": target, "converted_amount": amount * joules[source] / joules[target],
                          "conversion_basis": "1 kWh = 3.6 MJ"}
            else:
                raise ValueError("operation 仅支持 generation、capacity_factor、emissions、convert")
        print(json.dumps(_json_ready(result), ensure_ascii=False, allow_nan=False, separators=(",", ":")))
        return 0
    except (ValueError, ArithmeticError) as error:
        print(f"参数或计算错误：{error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
