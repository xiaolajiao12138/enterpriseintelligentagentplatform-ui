# 固定业务计算工具

两个脚本直接计算用户输入，均为 Python 标准库程序。平台固定入口后通过 `python3 <entry> '<JSON对象>'` 执行，`argumentOrder` 保持空数组，使完整参数对象位于 `sys.argv[1]`。成功时 stdout 只有一个 JSON 对象；参数或计算错误时退出码为 `2`，stdout 为空，stderr 给出简洁错误。脚本不启动 shell、不联网、不读写文件，也不提供模拟企业数据。

`schemas.json` 顶层只有 `energy_metrics`、`investment_analysis` 两个键，各值直接为该脚本的参数 JSON Schema 2020-12。创建固定脚本版本时，将对应值作为 `argumentsSchema`，设置 `interpreter: python3`、`argumentOrder: []`，上传同名 `.py` 文件；工具的原生调用名由平台生成，Agent 根据已绑定工具的描述选择，不硬编码资源 ID。维护源本身不会自动发布。

## 能源指标

| operation | 必填参数 | 主要输出 |
| --- | --- | --- |
| `generation` | `capacity_mw`、`utilization_hours` | `generation_mwh`、`generation_kwh` |
| `capacity_factor` | `capacity_mw`、`generation_mwh` | `capacity_factor`（比例）、`capacity_factor_percent`；`period_hours` 缺省 8760 并回显来源 |
| `emissions` | `electricity_mwh`、`emission_factor_tco2_per_mwh` | `emissions_tco2`，无默认排放因子 |
| `convert` | `amount`、`from_unit`、`to_unit` | `converted_amount`，支持 kWh/MWh/GWh/MJ/GJ |

利用小时乘容量得到电量；容量因子为电量除以容量与期间小时数之积。能量按 `1 kWh = 3.6 MJ` 转换，MW/kW 是功率，不属于可转换单位。能源量与排放因子非负，分母容量和期间时长大于零；不截断超过 100% 的容量因子。

下列输入均为**用法示例，不代表任何企业或项目的真实数据**：

```sh
PYTHONDONTWRITEBYTECODE=1 /usr/bin/python3 business-tools/energy_metrics.py '{"operation":"generation","capacity_mw":100,"utilization_hours":2000}'
PYTHONDONTWRITEBYTECODE=1 /usr/bin/python3 business-tools/energy_metrics.py '{"operation":"capacity_factor","capacity_mw":100,"generation_mwh":438000}'
PYTHONDONTWRITEBYTECODE=1 /usr/bin/python3 business-tools/energy_metrics.py '{"operation":"emissions","electricity_mwh":1000,"emission_factor_tco2_per_mwh":0.5}'
PYTHONDONTWRITEBYTECODE=1 /usr/bin/python3 business-tools/energy_metrics.py '{"operation":"convert","amount":1,"from_unit":"kWh","to_unit":"MJ"}'
```

分别得到 200000 MWh / 200000000 kWh、0.5 / 50%（8760 h）、500 tCO2、3.6 MJ。示例因子 0.5 仅用于演示，实际核算应提供适用地区、年份和来源。

## 投资测算

输入 `initial_investment > 0`、非空 `annual_cash_flows` 和 `discount_rate > -1`；折现率是小数，8% 填 `0.08`。现金流允许负数；`salvage_value` 缺省 0，并额外加在最后一年，若残值已包含在年度净现金流中则不要重复填写。全部金额使用 `unit`，缺省万元。

```sh
PYTHONDONTWRITEBYTECODE=1 /usr/bin/python3 business-tools/investment_analysis.py '{"initial_investment":1000,"annual_cash_flows":[400,400,400],"discount_rate":0.1,"salvage_value":100,"unit":"万元"}'
```

这是**模拟用法示例**：NPV 约为 69.872276 万元，简单回收期为 2.4 年，折现回收期约为 2.814 年；以脚本完整输出为准。第 0 期为负初始投资，各年现金流固定为年末口径。输出包括 `npv`、`irr`（小数）、`irr_percent`、两种回收期、`total_net_cashflow`、含第 0 期的 `cash_flow_table` 和计算假设。

IRR 在 `r > -1` 范围内计算。只有现金流恰好一次变号、可由正折现因子多项式证明唯一时才报告数值；没有正回流或多次变号均返回 `irr: null` 及 `irr_reason`。超出可表示利率范围也明确返回 null。回收期按累计现金流首次从负转非负进行年内线性插值，是估计年数，不能解释为精确日期；后续现金流反转须结合明细判断，未回收返回 null。

脚本内部用 50 位 Decimal 计算金额与能源量，结果作为标准 JSON 有限数字输出。布尔值、数字字符串、NaN/Infinity 被拒绝；结果超出 JSON 数值表示范围时明确失败，不返回无穷或下溢假零。该工具不推断税率、融资、折旧、排放因子和企业经营数据，不能单凭计算结果替代投资决策。
