-- 投资智能体 10 组 HTTP 请求与引用工具草稿。
-- 在已执行 017 增量的目标库用 psql/vsql 开启 ON_ERROR_STOP 后执行。
-- 默认通过同机投资网关 HTTPS 8088 转发，异机部署时使用已登记的投资网关 HTTPS 源。
-- 本批次使用稳定资源 ID。遇到已有 ID 时，主键冲突将回滚整个事务。
-- 平台使用双向 TLS 连接网关并按执行人生成 x-agentPlatform-user。
BEGIN;

DO
$investment_tool_seed$
    DECLARE
        anchor_agent_id  CONSTANT text        := '8c283537-3ae0-4b97-ba04-04e7089745a4';
        owner_org        CONSTANT text        := '16a059e7ad1e518fc3f8d154b808196a';
upstream_base    CONSTANT text        := 'https://gims.sec.com.cn/agentGateway/api/proxy/agent-service/api/internal/investment-tools/';
        catalog_category CONSTANT text        := '投资业务';
        version_notes    CONSTANT text        := '投资智能体独立工具接口初始草稿';
        imported_at      CONSTANT timestamptz := CURRENT_TIMESTAMP;
        common_fields    CONSTANT text        := '["method","url","timeoutSeconds","bodyEncoding","headers","body","inputSchema","parameterMapping","outputMapping","outputSchema","responseType","successStatusCodes","authMode"]';
        read_only_fields CONSTANT text        := '["method","url","timeoutSeconds","bodyEncoding","headers","body","inputSchema","parameterMapping","outputMapping","outputSchema","responseType","successStatusCodes","authMode","readOnly"]';
        response_paths   CONSTANT text        := '{"toolName":"/toolName","traceId":"/traceId","requestId":"/requestId","runId":"/runId","result":"/result","artifacts":"/artifacts"}';
        owner_principal           text;
        entry                     record;
        http_id                   text;
        tool_id                   text;
        http_draft                text;
        tool_draft                text;
    BEGIN
        -- 草稿继承已确认的智能体维护归属。定义摘要按该组织及导入配置计算。
        SELECT agent.owner_principal_id
        INTO owner_principal
        FROM newplatform.asset_resource agent
                 JOIN newplatform.iam_principal principal
                      ON principal.id = agent.owner_principal_id AND principal.status_cd = 'VALID'
        WHERE agent.id = anchor_agent_id
          AND agent.resource_type = 'AGENT'
          AND agent.status_cd = 'VALID'
          AND agent.owner_org_id = owner_org;
        IF owner_principal IS NULL THEN
            RAISE EXCEPTION '找不到有效的目标智能体及维护归属，核对资源 ID % 和组织 ID %', anchor_agent_id, owner_org;
        END IF;

        -- 每项包含工具代码、展示说明、只读性、依赖及摘要、入参、正文映射和返参。
        FOR entry IN
            SELECT *
            FROM (VALUES ('list_authorized_projects',
                          '查询当前用户可访问项目',
                          '查询当前登录用户在指定范围内有权访问的项目，可按名称或编码筛选。',
                          TRUE,
                          '9249a415-902b-3d15-92f8-1d606d1e3699',
                          'd6408f4cb8b93d7ee9b01275fa35250ca8c8a8f3c5a814fdd1944240c1b955d3',
                          '046ecf457d21e6488f5d4c042debd50871a519261d0da6595ecc2208463700a7',
                          $json${
               "type": "object",
               "properties": {
                 "enumItem": {"type":["string","integer"],"description":"项目范围。0 为境外，1 为国内，2 为轻资产，省略默认境外。","enum":["0","1","2",0,1,2],"default":"0"},
                 "keyword": {"type":"string","description":"项目编码或名称的模糊关键词。省略或留空时返回当前范围内全部授权项目。"}
               },
               "additionalProperties": false
             }$json$,
                          '{"enumItem":{"in":"body","name":"enumItem"},"keyword":{"in":"body","name":"keyword"}}',
                          $json${
               "type": "object",
               "properties": {
                 "toolName": {"type":"string","description":"投资服务执行的工具名称。","const":"list_authorized_projects"},
                 "traceId": {"type":"string","description":"投资服务链路 ID。"},
                 "requestId": {"type":"string","description":"投资服务请求 ID。"},
                 "runId": {"type":"string","description":"工具运行 ID。"},
                 "result": {
                   "type": "object",
                   "properties": {
                     "projects": {
                       "type": "array",
                       "description": "授权项目数组，无结果时为空数组。",
                       "items": {
                         "type": "object",
                         "properties": {"projectId":{"type":"string","description":"项目编码。"},"projectName":{"type":"string","description":"项目名称。"}},
                         "required": ["projectId","projectName"]
                       }
                     },
                     "hasMore": {"type":"boolean","description":"当前返回全部匹配结果，该值为 false。"}
                   },
                   "required": ["projects","hasMore"]
                 },
                 "artifacts": {
                   "type": "array",
                   "description": "发布的附件元数据，普通查询通常为空数组。",
                   "items": {
                     "type": "object",
                     "properties": {
                       "artifactId": {"type":"string","description":"投资服务的附件 ID。"},
                       "artifactKey": {"type":"string","description":"附件当前版本的幂等键。"},
                       "fileName": {"type":"string","description":"用户可见文件名。"},
                       "contentType": {"type":"string","description":"文件 MIME 类型。"},
                       "fileSize": {"type":"integer","description":"附件大小，单位字节。"},
                       "downloadPath": {"type":"string","description":"投资服务返回的相对下载路径，访问时由投资服务校验权限。"},
                       "logicalFileId": {"type":["string","null"],"description":"可选的运行内逻辑附件 ID。"}
                     }
                   }
                 }
               },
               "additionalProperties": false,
               "required": ["toolName","result"]
             }$json$),
                         ('get_project_info',
                          '查询项目明细',
                          '查询已授权的一个或多个境外项目明细。',
                          TRUE,
                          '722d7339-5087-395b-91ec-bc25f16039a5',
                          '6c086eeb66d64e1c49b6dd4e67392213f3370c9d151e8138a831289f0527d9a4',
                          '7e11cf9603265a22f72a4d14b3c14370b855ce25f8467d585748c048a05bc0c7',
                          $json${
               "type": "object",
               "properties": {
                 "projectId": {
                   "description": "单项目传编码字符串，多项目传非空编码数组，按原顺序去重。与旧式项目引用二选一。",
                   "oneOf": [{"type":"string","minLength":1},{"type":"array","minItems":1,"items":{"type":"string","minLength":1}}]
                 },
                 "projectReferenceType": {"type":"string","description":"旧式单项目引用类型，须与 projectReference 成对使用。","enum":["projectId","projectName","candidateOrdinal"]},
                 "projectReference": {"type":"string","description":"按旧式引用类型传编码、名称或候选序号文本。","minLength":1}
               },
               "additionalProperties": false,
               "oneOf": [{"required":["projectId"],"not":{"anyOf":[{"required":["projectReferenceType"]},{"required":["projectReference"]}]}},{"required":["projectReferenceType","projectReference"],"not":{"required":["projectId"]}}]
             }$json$,
                          '{"projectId":{"in":"body","name":"projectId"},"projectReferenceType":{"in":"body","name":"projectReferenceType"},"projectReference":{"in":"body","name":"projectReference"}}',
                          $json${
               "type": "object",
               "properties": {
                 "toolName": {"type":"string","description":"投资服务执行的工具名称。","const":"get_project_info"},
                 "traceId": {"type":"string","description":"投资服务链路 ID。"},
                 "requestId": {"type":"string","description":"投资服务请求 ID。"},
                 "runId": {"type":"string","description":"工具运行 ID。"},
                 "result": {
                   "type": "object",
                   "description": "字符串输入返回单项目明细，数组输入返回 projects，待选择时返回澄清信息。",
                   "anyOf": [{"type":"object","properties":{"项目编码":{"type":"string","description":"项目编码。"},"项目基本信息":{"type":"object","description":"按中文标签展开的项目主数据。"},"股东信息":{"type":"array","description":"项目股东信息。","items":{"type":"object","properties":{"股权架构层级":{"type":"array","description":"从根节点至当前股东的层级。","items":{"type":"string"}},"股东信息":{"type":"object","description":"按中文标签展开的股东信息。"}}}}},"required":["项目编码"]},{"type":"object","properties":{"projects":{"type":"array","description":"按请求编码顺序返回的项目明细。","items":{"type":"object","properties":{"项目编码":{"type":"string","description":"项目编码。"},"项目基本信息":{"type":"object","description":"按中文标签展开的项目主数据。"},"股东信息":{"type":"array","description":"项目股东信息。","items":{"type":"object","properties":{"股权架构层级":{"type":"array","description":"从根节点至当前股东的层级。","items":{"type":"string"}},"股东信息":{"type":"object","description":"按中文标签展开的股东信息。"}}}}},"required":["项目编码"]}}},"required":["projects"]},{"type":"object","properties":{"status":{"type":"string","description":"需用户确认项目。","const":"PROJECT_REQUIRED"},"message":{"type":"string","description":"项目选择提示。"},"clarification":{"type":"string","description":"项目解析说明。"},"candidates":{"type":"array","description":"授权范围内的候选项目。","items":{"type":"object","properties":{"projectId":{"type":"string","description":"项目编码。"},"projectName":{"type":"string","description":"项目名称。"},"ordinal":{"type":"integer","description":"候选序号。"}}}}},"required":["status","message"]}]
                 },
                 "artifacts": {
                   "type": "array",
                   "description": "发布的附件元数据，普通查询通常为空数组。",
                   "items": {
                     "type": "object",
                     "properties": {
                       "artifactId": {"type":"string","description":"投资服务的附件 ID。"},
                       "artifactKey": {"type":"string","description":"附件当前版本的幂等键。"},
                       "fileName": {"type":"string","description":"用户可见文件名。"},
                       "contentType": {"type":"string","description":"文件 MIME 类型。"},
                       "fileSize": {"type":"integer","description":"附件大小，单位字节。"},
                       "downloadPath": {"type":"string","description":"投资服务返回的相对下载路径，访问时由投资服务校验权限。"},
                       "logicalFileId": {"type":["string","null"],"description":"可选的运行内逻辑附件 ID。"}
                     }
                   }
                 }
               },
               "additionalProperties": false,
               "required": ["toolName","result"]
             }$json$),
                         ('get_project_phase_progress',
                          '查询项目阶段及进度',
                          '查询已授权项目的当前阶段和全部阶段进展，工作内容以阶段 workList 为准。',
                          TRUE,
                          'ed840d64-4723-3c2d-8941-09e7736e7a61',
                          'd5726e1d436e025a376084102e8936e64adf4b626a847d6fa2bdc50b087b5306',
                          '9cc20d12758e37c967678a48491529d370565b8dd441ebe53a4a03acac51b1d0',
                          $json${
               "type": "object",
               "properties": {
                 "project_id": {"type":"string","description":"用户明确选定的项目编码。与项目名称、候选序号三选一，优先传已授权编码。"},
                 "project_name": {"type":"string","description":"用户明确选定的项目名称。服务端只在授权范围内解析。"},
                 "candidate_ordinal": {"type":"integer","description":"已有候选列表中从 1 开始的序号。独立请求优先用项目编码。","minimum":1}
               },
               "additionalProperties": false
             }$json$,
                          '{"project_id":{"in":"body","name":"project_id"},"project_name":{"in":"body","name":"project_name"},"candidate_ordinal":{"in":"body","name":"candidate_ordinal"}}',
                          $json${
               "type": "object",
               "properties": {
                 "toolName": {"type":"string","description":"投资服务执行的工具名称。","const":"get_project_phase_progress"},
                 "traceId": {"type":"string","description":"投资服务链路 ID。"},
                 "requestId": {"type":"string","description":"投资服务请求 ID。"},
                 "runId": {"type":"string","description":"工具运行 ID。"},
                 "result": {
                   "type": "object",
                   "description": "阶段进展或需要先确认项目。",
                   "anyOf": [{"type":"object","properties":{"currentStage":{"type":["string","null"],"description":"当前阶段名称。"},"currentStageWorkList":{"type":"array","description":"当前阶段工作内容。","items":{"type":"string"}},"currentStageWorkContentAvailable":{"type":"boolean","description":"当前阶段是否有可用工作内容。"},"currentPhase":{"type":["object","null"],"description":"当前阶段上游结果。"},"stageProgress":{"type":"object","description":"全部阶段进展。list 按项目分组，阶段项含 workList。"},"workContentSourceNote":{"type":"string","description":"工作内容来源说明。"}},"required":["stageProgress","currentStageWorkContentAvailable"]},{"type":"object","properties":{"status":{"type":"string","description":"需用户确认项目。","const":"PROJECT_REQUIRED"},"message":{"type":"string","description":"项目选择提示。"},"clarification":{"type":"string","description":"项目解析说明。"},"candidates":{"type":"array","description":"授权范围内的候选项目。","items":{"type":"object","properties":{"projectId":{"type":"string","description":"项目编码。"},"projectName":{"type":"string","description":"项目名称。"},"ordinal":{"type":"integer","description":"候选序号。"}}}}},"required":["status","message"]}]
                 },
                 "artifacts": {
                   "type": "array",
                   "description": "发布的附件元数据，普通查询通常为空数组。",
                   "items": {
                     "type": "object",
                     "properties": {
                       "artifactId": {"type":"string","description":"投资服务的附件 ID。"},
                       "artifactKey": {"type":"string","description":"附件当前版本的幂等键。"},
                       "fileName": {"type":"string","description":"用户可见文件名。"},
                       "contentType": {"type":"string","description":"文件 MIME 类型。"},
                       "fileSize": {"type":"integer","description":"附件大小，单位字节。"},
                       "downloadPath": {"type":"string","description":"投资服务返回的相对下载路径，访问时由投资服务校验权限。"},
                       "logicalFileId": {"type":["string","null"],"description":"可选的运行内逻辑附件 ID。"}
                     }
                   }
                 }
               },
               "additionalProperties": false,
               "required": ["toolName","result"]
             }$json$),
                         ('get_template_configuration',
                          '查询项目阶段和工作内容模板',
                          '查询授权项目指定阶段与工作内容对应的模板配置。',
                          TRUE,
                          '25217e68-3ff4-30f3-8753-ed6b38db13da',
                          '36f291c5ff68039a02ff6616c2679ddbef22b14833c4384565fc8d4c4572089a',
                          '35bc605fdbf2d5d81068d08036e55a973637a813ff8486dcc47abe9b099b9c7e',
                          $json${
               "type": "object",
               "properties": {
                 "project_id": {"type":"string","description":"用户明确选定的项目编码。与项目名称、候选序号三选一，优先传已授权编码。"},
                 "project_name": {"type":"string","description":"用户明确选定的项目名称。服务端只在授权范围内解析。"},
                 "candidate_ordinal": {"type":"integer","description":"已有候选列表中从 1 开始的序号。独立请求优先用项目编码。","minimum":1},
                 "project_stage_name": {"type":"string","description":"阶段查询返回的项目阶段名称。"},
                 "work_content": {"type":"string","description":"所选阶段 workList 中的工作内容。"}
               },
               "additionalProperties": false,
               "required": ["project_stage_name","work_content"]
             }$json$,
                          '{"project_id":{"in":"body","name":"project_id"},"project_name":{"in":"body","name":"project_name"},"candidate_ordinal":{"in":"body","name":"candidate_ordinal"},"project_stage_name":{"in":"body","name":"project_stage_name"},"work_content":{"in":"body","name":"work_content"}}',
                          $json${
               "type": "object",
               "properties": {
                 "toolName": {"type":"string","description":"投资服务执行的工具名称。","const":"get_template_configuration"},
                 "traceId": {"type":"string","description":"投资服务链路 ID。"},
                 "requestId": {"type":"string","description":"投资服务请求 ID。"},
                 "runId": {"type":"string","description":"工具运行 ID。"},
                 "result": {
                   "type": "object",
                   "description": "上游配置或需要先确认项目。",
                   "anyOf": [{"type":"object","properties":{"code":{"type":["integer","null"],"description":"上游业务码，200 表示可读取 data。"},"msg":{"type":["string","null"],"description":"上游结果说明。"},"data":{"type":["object","null"],"description":"模板配置，未返回时可空。","properties":{"workContent":{"type":["string","null"],"description":"工作内容。"},"mainContent":{"type":["string","null"],"description":"主要工作内容。"},"responsibleUnit":{"type":["string","null"],"description":"负责部门。"},"predecessor":{"type":["string","null"],"description":"前置条件。"},"billMaterials":{"type":["array","null"],"description":"材料清单。"},"guidelinesHandling":{"type":["array","null"],"description":"办理指引及关联文件。"}}}},"required":["code"]},{"type":"object","properties":{"status":{"type":"string","description":"需用户确认项目。","const":"PROJECT_REQUIRED"},"message":{"type":"string","description":"项目选择提示。"},"clarification":{"type":"string","description":"项目解析说明。"},"candidates":{"type":"array","description":"授权范围内的候选项目。","items":{"type":"object","properties":{"projectId":{"type":"string","description":"项目编码。"},"projectName":{"type":"string","description":"项目名称。"},"ordinal":{"type":"integer","description":"候选序号。"}}}}},"required":["status","message"]}]
                 },
                 "artifacts": {
                   "type": "array",
                   "description": "发布的附件元数据，普通查询通常为空数组。",
                   "items": {
                     "type": "object",
                     "properties": {
                       "artifactId": {"type":"string","description":"投资服务的附件 ID。"},
                       "artifactKey": {"type":"string","description":"附件当前版本的幂等键。"},
                       "fileName": {"type":"string","description":"用户可见文件名。"},
                       "contentType": {"type":"string","description":"文件 MIME 类型。"},
                       "fileSize": {"type":"integer","description":"附件大小，单位字节。"},
                       "downloadPath": {"type":"string","description":"投资服务返回的相对下载路径，访问时由投资服务校验权限。"},
                       "logicalFileId": {"type":["string","null"],"description":"可选的运行内逻辑附件 ID。"}
                     }
                   }
                 }
               },
               "additionalProperties": false,
               "required": ["toolName","result"]
             }$json$),
                         ('query_capital_report_data',
                          '查询项目资金数据',
                          '查询用户已获授权的境外项目资金汇总和科目树，省略查询年月时使用投资服务的上月口径。',
                          TRUE,
                          '60a832bc-c429-3d78-ab82-6875bee48fde',
                          '4eedeabf25d9e58dda9b9fef661fa4b93db37128f6429390a9b39916857fe791',
                          '9ca92173032502feb7ae738d38bb78ebbb320abd6253b446a44104c974b1a064',
                          $json${
               "type": "object",
               "properties": {
                 "projectId": {"type":"string","description":"用户明确选定的项目编码。与项目名称、候选序号三选一，优先传已授权编码。"},
                 "projectName": {"type":"string","description":"用户明确选定的项目名称。服务端只在授权范围内解析。"},
                 "candidateOrdinal": {"type":"integer","description":"已有候选列表中从 1 开始的序号。独立请求优先用项目编码。","minimum":1},
                 "year": {"type":"integer","description":"查询年份，须与 month 同时填写。","minimum":1},
                 "month": {"type":"integer","description":"查询月份，须与 year 同时填写。","minimum":1,"maximum":12}
               },
               "additionalProperties": false,
               "dependentRequired": {"year":["month"],"month":["year"]}
             }$json$,
                          '{"projectId":{"in":"body","name":"projectId"},"projectName":{"in":"body","name":"projectName"},"candidateOrdinal":{"in":"body","name":"candidateOrdinal"},"year":{"in":"body","name":"year"},"month":{"in":"body","name":"month"}}',
                          $json${
               "type": "object",
               "properties": {
                 "toolName": {"type":"string","description":"投资服务执行的工具名称。","const":"query_capital_report_data"},
                 "traceId": {"type":"string","description":"投资服务链路 ID。"},
                 "requestId": {"type":"string","description":"投资服务请求 ID。"},
                 "runId": {"type":"string","description":"工具运行 ID。"},
                 "result": {
                   "type": "object",
                   "properties": {
                     "status": {"type":"string","description":"资金数据已就绪。","const":"DATA_READY"},
                     "projectId": {"type":"string","description":"经复核的项目编码。"},
                     "projectName": {"type":"string","description":"项目名称，可为空串。"},
                     "year": {"type":"integer","description":"实际年份。"},
                     "month": {"type":"integer","description":"实际月份。"},
                     "snapshotId": {"type":"string","description":"投资服务该次调用的资金快照 ID。"},
                     "data": {
                       "type": "object",
                       "description": "境外项目资金汇总及科目树。",
                       "properties": {
                         "factoryFullName": {"type":["string","null"],"description":"组织全称。"},
                         "projCode": {"type":["string","null"],"description":"项目编码。"},
                         "projName": {"type":["string","null"],"description":"项目名称。"},
                         "summaryList": {"type":["array","null"],"description":"项目汇总科目树。"},
                         "totalInvestment": {"type":["number","null"],"description":"投资总额。"},
                         "totalExpenditure": {"type":["number","null"],"description":"支出总额。"},
                         "totalProportion": {"type":["string","null"],"description":"支出占投资总额比例。"},
                         "totalAmountSigned": {"type":["number","null"],"description":"合同签署总额。"},
                         "totalContractAmount": {"type":["number","null"],"description":"合同已支付总额。"},
                         "totalReimbursementAmount": {"type":["number","null"],"description":"费用报销已支付总额。"}
                       }
                     }
                   },
                   "required": ["status","projectId","year","month","data"]
                 },
                 "artifacts": {
                   "type": "array",
                   "description": "发布的附件元数据，普通查询通常为空数组。",
                   "items": {
                     "type": "object",
                     "properties": {
                       "artifactId": {"type":"string","description":"投资服务的附件 ID。"},
                       "artifactKey": {"type":"string","description":"附件当前版本的幂等键。"},
                       "fileName": {"type":"string","description":"用户可见文件名。"},
                       "contentType": {"type":"string","description":"文件 MIME 类型。"},
                       "fileSize": {"type":"integer","description":"附件大小，单位字节。"},
                       "downloadPath": {"type":"string","description":"投资服务返回的相对下载路径，访问时由投资服务校验权限。"},
                       "logicalFileId": {"type":["string","null"],"description":"可选的运行内逻辑附件 ID。"}
                     }
                   }
                 }
               },
               "additionalProperties": false,
               "required": ["toolName","result"]
             }$json$),
                         ('generate_project_flow_html',
                          '生成项目流程 HTML',
                          '为授权项目按阶段和工作内容生成并发布 HTML 附件。 当前平台仅支持只读 HTTP 能力，本条保留为待接入草稿。',
                          FALSE,
                          '9d5405d4-01d9-3cc1-89eb-3e68aa70c949',
                          '322fa35146c62f37c339187a95124de658ccf0c448ebc761d90059d924d8e9b4',
                          'c7c4bf84616b74400cd5b7aa232b6ace4079cf4f6e0bed5e5ec670a75bc1fe01',
                          $json${
               "type": "object",
               "properties": {
                 "projectId": {"type":"string","description":"用户明确选定的项目编码。与项目名称、候选序号三选一，优先传已授权编码。"},
                 "projectName": {"type":"string","description":"用户明确选定的项目名称。服务端只在授权范围内解析。"},
                 "candidateOrdinal": {"type":"integer","description":"已有候选列表中从 1 开始的序号。独立请求优先用项目编码。","minimum":1},
                 "projectStageName": {"type":"string","description":"用户选定的阶段。省略时使用项目当前阶段。"},
                 "workContent": {"type":"string","description":"用户从对应阶段 workList 中选择的工作内容。"}
               },
               "additionalProperties": false,
               "required": ["workContent"]
             }$json$,
                          '{"projectId":{"in":"body","name":"projectId"},"projectName":{"in":"body","name":"projectName"},"candidateOrdinal":{"in":"body","name":"candidateOrdinal"},"projectStageName":{"in":"body","name":"projectStageName"},"workContent":{"in":"body","name":"workContent"}}',
                          $json${
               "type": "object",
               "properties": {
                 "toolName": {"type":"string","description":"投资服务执行的工具名称。","const":"generate_project_flow_html"},
                 "traceId": {"type":"string","description":"投资服务链路 ID。"},
                 "requestId": {"type":"string","description":"投资服务请求 ID。"},
                 "runId": {"type":"string","description":"工具运行 ID。"},
                 "result": {
                   "type": "object",
                   "properties": {
                     "status": {"type":"string","description":"流程文件生成完成。","const":"GENERATED"},
                     "fileName": {"type":"string","description":"生成的 HTML 文件名。"},
                     "projectStageName": {"type":"string","description":"实际使用的项目阶段。"},
                     "workContent": {"type":"string","description":"实际使用的工作内容。"}
                   },
                   "required": ["status","fileName"]
                 },
                 "artifacts": {
                   "type": "array",
                   "description": "发布的附件元数据，普通查询通常为空数组。",
                   "items": {
                     "type": "object",
                     "properties": {
                       "artifactId": {"type":"string","description":"投资服务的附件 ID。"},
                       "artifactKey": {"type":"string","description":"附件当前版本的幂等键。"},
                       "fileName": {"type":"string","description":"用户可见文件名。"},
                       "contentType": {"type":"string","description":"文件 MIME 类型。"},
                       "fileSize": {"type":"integer","description":"附件大小，单位字节。"},
                       "downloadPath": {"type":"string","description":"投资服务返回的相对下载路径，访问时由投资服务校验权限。"},
                       "logicalFileId": {"type":["string","null"],"description":"可选的运行内逻辑附件 ID。"}
                     }
                   }
                 }
               },
               "additionalProperties": false,
               "required": ["toolName","result"]
             }$json$),
                         ('query_customer_business',
                          '查询客户商务数据',
                          '按 CRM 查询类型读取客户、联系人、待办、活动及资源，保留数据来源与范围。',
                          TRUE,
                          '5ad68d2a-a9f7-3b86-877e-2befbfd8bf3d',
                          'ba84006525b7d9267dd0db180f93963eec17f95743642976359a0382a99c13ca',
                          '0472bca765faf3c390238149382f2e776cdb43be3db1ac8590d2a09b356562bb',
                          $json${
               "type": "object",
               "properties": {
                 "queryType": {
                   "type": "string",
                   "description": "查询类型。按对应类型传客户或活动 ID，检索类支持适用的筛选和分页。",
                   "enum": ["CAPABILITIES","CUSTOMERS","CUSTOMER_DETAIL","CUSTOMER_CONTACTS","CUSTOMER_PROFILE","CUSTOMER_RELATED","CUSTOMER_TODOS","CUSTOMER_REVISIONS","CUSTOMER_RESOURCES","ACTIVITIES","ACTIVITY_DETAIL","ACTIVITY_FOLLOW_UPS","ACTIVITY_ATTACHMENTS","RESOURCES"]
                 },
                 "customerId": {"type":["integer","null"],"description":"已确认的 CRM 客户 ID。CUSTOMER_* 必填，ACTIVITIES 或 RESOURCES 可选。","minimum":1},
                 "activityId": {"type":["integer","null"],"description":"已确认的活动 ID。ACTIVITY_DETAIL、ACTIVITY_FOLLOW_UPS、ACTIVITY_ATTACHMENTS 必填。","minimum":1},
                 "filters": {
                   "type": ["object","null"],
                   "description": "检索类使用对应筛选。其余分支省略。",
                   "properties": {
                     "keyword": {"type":["string","null"],"description":"客户、待办、活动或资源关键词。","maxLength":200},
                     "industry": {"type":["string","null"],"description":"仅 CUSTOMERS，行业原值。","maxLength":128},
                     "owner": {"type":["string","null"],"description":"仅 CUSTOMERS、CUSTOMER_TODOS、ACTIVITIES，负责人或执行人。","maxLength":128},
                     "region": {"type":["string","null"],"description":"仅 CUSTOMERS，地区。","maxLength":128},
                     "status": {"type":["string","null"],"description":"仅 CUSTOMERS 或 CUSTOMER_TODOS。待办支持 Pending、Inprogress、Finished。","maxLength":32},
                     "category": {"type":["string","null"],"description":"仅 CUSTOMERS，客户分类。","maxLength":32},
                     "activityType": {"type":["string","null"],"description":"仅 ACTIVITIES，活动类型。","maxLength":64},
                     "stage": {"type":["string","null"],"description":"仅 ACTIVITIES，活动阶段。","maxLength":32},
                     "dateFrom": {"type":["string","null"],"description":"仅 ACTIVITIES 或 CUSTOMER_TODOS，含起始日。","format":"date"},
                     "dateTo": {"type":["string","null"],"description":"仅 ACTIVITIES 或 CUSTOMER_TODOS，含结束日，须不早于 dateFrom。","format":"date"},
                     "resourceType": {"type":["string","null"],"description":"仅 RESOURCES，资源类型。","enum":["PROFILE","PROJECT","RELATION","BID",null]}
                   },
                   "additionalProperties": false
                 },
                 "page": {"type":["integer","null"],"description":"页码，省略或 null 默认 1。","minimum":1,"default":1},
                 "size": {"type":["integer","null"],"description":"每页条数，省略或 null 默认 20，最大 100。","minimum":1,"maximum":100,"default":20}
               },
               "additionalProperties": false,
               "required": ["queryType"]
             }$json$,
                          '{"queryType":{"in":"body","name":"queryType"},"customerId":{"in":"body","name":"customerId"},"activityId":{"in":"body","name":"activityId"},"filters":{"in":"body","name":"filters"},"page":{"in":"body","name":"page"},"size":{"in":"body","name":"size"}}',
                          $json${
               "type": "object",
               "properties": {
                 "toolName": {"type":"string","description":"投资服务执行的工具名称。","const":"query_customer_business"},
                 "traceId": {"type":"string","description":"投资服务链路 ID。"},
                 "requestId": {"type":"string","description":"投资服务请求 ID。"},
                 "runId": {"type":"string","description":"工具运行 ID。"},
                 "result": {
                   "type": "object",
                   "properties": {
                     "module": {"type":"string","description":"CRM 业务模块。"},
                     "queryType": {
                       "type": "string",
                       "description": "实际查询类型。",
                       "enum": ["CAPABILITIES","CUSTOMERS","CUSTOMER_DETAIL","CUSTOMER_CONTACTS","CUSTOMER_PROFILE","CUSTOMER_RELATED","CUSTOMER_TODOS","CUSTOMER_REVISIONS","CUSTOMER_RESOURCES","ACTIVITIES","ACTIVITY_DETAIL","ACTIVITY_FOLLOW_UPS","ACTIVITY_ATTACHMENTS","RESOURCES"]
                     },
                     "fetchedAt": {"type":"string","description":"读取时间。"},
                     "data": {"description":"CRM 原业务载荷，结构取决于 queryType。"},
                     "sources": {"type":"array","description":"数据来源。","items":{"type":"string"}},
                     "notes": {"type":"array","description":"资料范围和兼容说明。","items":{"type":"string"}}
                   },
                   "required": ["module","queryType","data"]
                 },
                 "artifacts": {
                   "type": "array",
                   "description": "发布的附件元数据，普通查询通常为空数组。",
                   "items": {
                     "type": "object",
                     "properties": {
                       "artifactId": {"type":"string","description":"投资服务的附件 ID。"},
                       "artifactKey": {"type":"string","description":"附件当前版本的幂等键。"},
                       "fileName": {"type":"string","description":"用户可见文件名。"},
                       "contentType": {"type":"string","description":"文件 MIME 类型。"},
                       "fileSize": {"type":"integer","description":"附件大小，单位字节。"},
                       "downloadPath": {"type":"string","description":"投资服务返回的相对下载路径，访问时由投资服务校验权限。"},
                       "logicalFileId": {"type":["string","null"],"description":"可选的运行内逻辑附件 ID。"}
                     }
                   }
                 }
               },
               "additionalProperties": false,
               "required": ["toolName","result"]
             }$json$),
                         ('query_handling_guide_template_items',
                          '查询办理指引模板项',
                          '按归属模板和项目类别查询真实的阶段与工作内容组合。',
                          TRUE,
                          '4402fc3b-c73a-38a4-83a3-8e3320d6dd6f',
                          'e47543539a2f37b7e4fc34ec3c1f44eb09c84d1b2d56c0a55e5abca7df8657a5',
                          'd4028e5be9aa791714b1e0b4fc071fa48eea65e0bc7737846b4d823ddb73b618',
                          $json${
               "type": "object",
               "properties": {
                 "templateName": {
                   "type": "string",
                   "description": "归属模板。海外可选议标类(自主开发)、并购类(联合开发)和投标类，境内及港澳台可选自主开发类、投标类和并购类。",
                   "enum": ["议标类(自主开发)","并购类(联合开发)","投标类","自主开发类","并购类"]
                 },
                 "projectCategory": {"type":"string","description":"项目类别。","enum":["海外","境内及港澳台"]}
               },
               "additionalProperties": false,
               "required": ["templateName","projectCategory"]
             }$json$,
                          '{"templateName":{"in":"body","name":"templateName"},"projectCategory":{"in":"body","name":"projectCategory"}}',
                          $json${
               "type": "object",
               "properties": {
                 "toolName": {"type":"string","description":"投资服务执行的工具名称。","const":"query_handling_guide_template_items"},
                 "traceId": {"type":"string","description":"投资服务链路 ID。"},
                 "requestId": {"type":"string","description":"投资服务请求 ID。"},
                 "runId": {"type":"string","description":"工具运行 ID。"},
                 "result": {
                   "type": "object",
                   "properties": {
                     "status": {"type":"string","description":"READY 有候选，EMPTY 无候选，其余状态按 message 处理。"},
                     "message": {"type":["string","null"],"description":"业务状态说明。"},
                     "externalCode": {"type":["string","null"],"description":"外部业务码。"},
                     "templateName": {"type":["string","null"],"description":"实际模板。"},
                     "projectCategory": {"type":["string","null"],"description":"实际查询类别。"},
                     "list": {
                       "type": "array",
                       "description": "项目阶段和工作内容的组合列表。",
                       "items": {
                         "type": "object",
                         "properties": {"projectStageName":{"type":"string","description":"项目阶段名称。"},"workContent":{"type":"string","description":"工作内容。"}}
                       }
                     }
                   },
                   "required": ["status","list"]
                 },
                 "artifacts": {
                   "type": "array",
                   "description": "发布的附件元数据，普通查询通常为空数组。",
                   "items": {
                     "type": "object",
                     "properties": {
                       "artifactId": {"type":"string","description":"投资服务的附件 ID。"},
                       "artifactKey": {"type":"string","description":"附件当前版本的幂等键。"},
                       "fileName": {"type":"string","description":"用户可见文件名。"},
                       "contentType": {"type":"string","description":"文件 MIME 类型。"},
                       "fileSize": {"type":"integer","description":"附件大小，单位字节。"},
                       "downloadPath": {"type":"string","description":"投资服务返回的相对下载路径，访问时由投资服务校验权限。"},
                       "logicalFileId": {"type":["string","null"],"description":"可选的运行内逻辑附件 ID。"}
                     }
                   }
                 }
               },
               "additionalProperties": false,
               "required": ["toolName","result"]
             }$json$),
                         ('create_handling_guide',
                          '创建已确认的办理指引',
                          '执行当前用户已经在投资表单确认的草稿，或读取原提交回执。 当前平台仅支持只读 HTTP 能力，本条保留为待接入草稿。',
                          FALSE,
                          '44545499-9b77-3828-95c2-6aaf58f48b0e',
                          '964cb612e324c420af2d14174ae53f76c0cff10792b57297696ae84e7eea13c3',
                          '169e9cd7898714a653dd7c2658ecbc9fe3ef0794ca3a0b2a20cb917a998f9edf',
                          $json${
               "type": "object",
               "properties": {"draftId":{"type":"string","description":"投资表单返回且已由当前用户确认的草稿 UUID。","format":"uuid","minLength":36,"maxLength":36}},
               "additionalProperties": false,
               "required": ["draftId"]
             }$json$,
                          '{"draftId":{"in":"body","name":"draftId"}}',
                          $json${
               "type": "object",
               "properties": {
                 "toolName": {"type":"string","description":"投资服务执行的工具名称。","const":"create_handling_guide"},
                 "traceId": {"type":"string","description":"投资服务链路 ID。"},
                 "requestId": {"type":"string","description":"投资服务请求 ID。"},
                 "runId": {"type":"string","description":"工具运行 ID。"},
                 "result": {
                   "type": "object",
                   "properties": {
                     "draftId": {"type":"string","description":"办理指引草稿 ID。"},
                     "status": {"type":"string","description":"SAVED 成功，PARTIAL 部分成功，UNKNOWN 须核查业务系统，CONFIRMATION_REQUIRED 须完成原表单。"},
                     "message": {"type":["string","null"],"description":"业务说明。"},
                     "externalCode": {"type":["string","null"],"description":"外部业务码。"},
                     "items": {
                       "type": "array",
                       "description": "按投资类型返回的子项回执。",
                       "items": {
                         "type": "object",
                         "properties": {
                           "draftId": {"type":"string","description":"所属草稿 ID。"},
                           "templateName": {"type":["string","null"],"description":"办理指引模板名称。"},
                           "status": {"type":"string","description":"单项创建状态。"},
                           "message": {"type":["string","null"],"description":"单项结果说明。"},
                           "externalCode": {"type":["string","null"],"description":"单项外部业务码。"}
                         }
                       }
                     },
                     "retryable": {"type":"boolean","description":"当前回执不支持自动重试。"},
                     "nextAction": {"type":"string","description":"处理原回执的下一步。"},
                     "modelInstruction": {"type":"string","description":"结果对应的回复约束。"}
                   },
                   "required": ["draftId","status","items"]
                 },
                 "artifacts": {
                   "type": "array",
                   "description": "发布的附件元数据，普通查询通常为空数组。",
                   "items": {
                     "type": "object",
                     "properties": {
                       "artifactId": {"type":"string","description":"投资服务的附件 ID。"},
                       "artifactKey": {"type":"string","description":"附件当前版本的幂等键。"},
                       "fileName": {"type":"string","description":"用户可见文件名。"},
                       "contentType": {"type":"string","description":"文件 MIME 类型。"},
                       "fileSize": {"type":"integer","description":"附件大小，单位字节。"},
                       "downloadPath": {"type":"string","description":"投资服务返回的相对下载路径，访问时由投资服务校验权限。"},
                       "logicalFileId": {"type":["string","null"],"description":"可选的运行内逻辑附件 ID。"}
                     }
                   }
                 }
               },
               "additionalProperties": false,
               "required": ["toolName","result"]
             }$json$),
                         ('generate_shenneng_ppt',
                          '生成深能 PPT',
                          '按深能 PPT Skill 的 deck-schema 生成可编辑 PPTX，自检通过后发布附件。 当前平台仅支持只读 HTTP 能力，本条保留为待接入草稿。',
                          FALSE,
                          '82addb0b-c6e8-38bc-a880-0f9dfb28cfcf',
                          'f593953a604e4d25253c57d50b0eb8891e3c799270619b10989afe884447d5c2',
                          'b7676493da9edc75bf53cdd05c37e9f3686527e64c92609bcb28fdaa7c738caa',
                          $json${
               "type": "object",
               "properties": {
                 "deckJson": {"type":"string","description":"符合 shenneng-ppt Skill deck-schema 的完整 JSON 文本。","minLength":2},
                 "fileName": {"type":"string","description":"目标文件名，支持中文、英文字母、数字、下划线和连字符，后缀为 .pptx。"}
               },
               "additionalProperties": false,
               "required": ["deckJson","fileName"]
             }$json$,
                          '{"deckJson":{"in":"body","name":"deckJson"},"fileName":{"in":"body","name":"fileName"}}',
                          $json${
               "type": "object",
               "properties": {
                 "toolName": {"type":"string","description":"投资服务执行的工具名称。","const":"generate_shenneng_ppt"},
                 "traceId": {"type":"string","description":"投资服务链路 ID。"},
                 "requestId": {"type":"string","description":"投资服务请求 ID。"},
                 "runId": {"type":"string","description":"工具运行 ID。"},
                 "result": {
                   "type": "object",
                   "properties": {
                     "status": {"type":"string","description":"PPT 已生成。","const":"GENERATED"},
                     "fileName": {"type":"string","description":"实际生成的 PPTX 文件名。"},
                     "fileSize": {"type":"integer","description":"实际 PPTX 大小，单位字节。"}
                   },
                   "required": ["status","fileName","fileSize"]
                 },
                 "artifacts": {
                   "type": "array",
                   "description": "发布的附件元数据，普通查询通常为空数组。",
                   "items": {
                     "type": "object",
                     "properties": {
                       "artifactId": {"type":"string","description":"投资服务的附件 ID。"},
                       "artifactKey": {"type":"string","description":"附件当前版本的幂等键。"},
                       "fileName": {"type":"string","description":"用户可见文件名。"},
                       "contentType": {"type":"string","description":"文件 MIME 类型。"},
                       "fileSize": {"type":"integer","description":"附件大小，单位字节。"},
                       "downloadPath": {"type":"string","description":"投资服务返回的相对下载路径，访问时由投资服务校验权限。"},
                       "logicalFileId": {"type":["string","null"],"description":"可选的运行内逻辑附件 ID。"}
                     }
                   }
                 }
               },
               "additionalProperties": false,
               "required": ["toolName","result"]
             }$json$)) AS config(tool_name, display_name, description, read_only, dependency_id,
                                 http_hash, tool_hash, input_schema, parameter_mapping, output_schema)
            LOOP
                http_id := 'investment-http-' || entry.tool_name;
                tool_id := 'investment-tool-' || entry.tool_name;
                http_draft := http_id || ':draft';
                tool_draft := tool_id || ':draft';

                INSERT INTO newplatform.asset_resource
                (id, record_resource_id, resource_type, owner_principal_id, owner_org_id,
                 lifecycle_status, published_version, created_at, updated_at)
                VALUES (http_id, http_id, 'HTTP_REQUEST', owner_principal, owner_org, 'DRAFT', 0, imported_at,
                        imported_at),
                       (tool_id, tool_id, 'TOOL', owner_principal, owner_org, 'DRAFT', 0, imported_at, imported_at);

                INSERT INTO newplatform.asset_revision
                (id, resource_id, resource_type, owner_principal_id, revision_kind, published_version, source_status,
                 name, description, category, emoji, version_notes, owner_org_id, owner_org_field_state,
                 definition_hash, created_at, updated_at)
                VALUES (http_draft, http_id, 'HTTP_REQUEST', owner_principal, 'DRAFT', 0, 'DRAFT',
                        '投资接口 · ' || entry.display_name, entry.description, catalog_category, '', version_notes,
                        owner_org, 'VALUE', entry.http_hash, imported_at, imported_at),
                       (tool_draft, tool_id, 'TOOL', owner_principal, 'DRAFT', 0, 'DRAFT',
                        '投资 · ' || entry.display_name, entry.description, catalog_category, '', version_notes,
                        owner_org, 'VALUE', entry.tool_hash, imported_at, imported_at);

                -- 017 允许只读字段为 TRUE 或缺省。发布和试跑均要求 TRUE。
                INSERT INTO newplatform.http_request_definition
                (revision_id, http_method, url, timeout_seconds, body_encoding, headers, "body",
                 input_schema, parameter_mapping, output_mapping, output_schema, response_type, success_status_codes,
                 auth_mode, read_only, configured_fields, blank_references, created_at, updated_at)
                VALUES (http_draft, 'POST', upstream_base || entry.tool_name, 60, 'JSON',
                        '{"Accept":"application/json"}', '{}',
                        entry.input_schema::json::text, entry.parameter_mapping::json::text, response_paths,
                        entry.output_schema::json::text, 'JSON', '[200]', 'NONE',
                        CASE WHEN entry.read_only THEN TRUE END,
                        CASE WHEN entry.read_only THEN read_only_fields ELSE common_fields END,
                        '[]', imported_at, imported_at);

                -- 引用工具从 HTTP 能力继承输入输出，发布时由平台固定目标版本。
                INSERT INTO newplatform.tool_definition
                (revision_id, tool_kind, http_request_resource_id, read_only, configured_fields,
                 blank_references, created_at, updated_at)
                VALUES (tool_draft, 'HTTP_REQUEST', http_id, entry.read_only, '["kind","httpRequestId","readOnly"]',
                        '[]', imported_at, imported_at);

                INSERT INTO newplatform.asset_dependency
                (id, revision_id, target_resource_id, binding_role, binding_key, binding_source,
                 ordinal, created_at, updated_at)
                VALUES (entry.dependency_id, tool_draft, http_id, 'httpRequestId', 'httpRequestId', 'CONFIG',
                        0, imported_at, imported_at);
            END LOOP;
    END
$investment_tool_seed$;

COMMIT;

SELECT tool.id                        AS tool_id,
       tool_draft.name                AS tool_name,
       http_resource.id               AS http_request_id,
       tool.lifecycle_status          AS tool_status,
       http_resource.lifecycle_status AS http_request_status,
       http.http_method,
       http.url,
       http.auth_mode,
       cfg.read_only
FROM newplatform.asset_resource tool
         JOIN newplatform.asset_revision tool_draft
              ON tool_draft.resource_id = tool.id AND tool_draft.revision_kind = 'DRAFT' AND
                 tool_draft.status_cd = 'VALID'
         JOIN newplatform.tool_definition cfg ON cfg.revision_id = tool_draft.id
         JOIN newplatform.asset_resource http_resource ON http_resource.id = cfg.http_request_resource_id
         JOIN newplatform.asset_revision http_draft
              ON http_draft.resource_id = http_resource.id AND http_draft.revision_kind = 'DRAFT' AND
                 http_draft.status_cd = 'VALID'
         JOIN newplatform.http_request_definition http ON http.revision_id = http_draft.id
WHERE tool.id = 'investment-tool-' || substring(http.url FROM '[^/]+$')
  AND http_resource.id = 'investment-http-' || substring(http.url FROM '[^/]+$')
  AND tool.status_cd = 'VALID'
  AND http_resource.status_cd = 'VALID'
ORDER BY tool.id;
