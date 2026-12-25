-- 来源：127.0.0.1:5432/agent_platform，模式 agent_platform，PostgreSQL 9.2.23
-- 目标：146.235.216.231:5432/agent_platform，模式 agent_platform，PostgreSQL 16.3
-- 补齐 10 张缺失表、9 个序列及其索引、约束、注释。
-- 本文件仅包含结构；请在单事务中执行，出现错误立即回滚。
-- 仅调整导出设置，保留表字段与数据库对象定义。

--
-- PostgreSQL database dump
--

SET statement_timeout = '30s';
SET client_encoding = 'UTF8';
SET standard_conforming_strings = on;
SET check_function_bodies = false;
SET client_min_messages = warning;

SET search_path = agent_platform, pg_catalog;

SET default_tablespace = '';

-- PostgreSQL 16 已移除 default_with_oids；普通表默认不含 OID。

--
-- Name: agent_news_article; Type: TABLE; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE TABLE agent_news_article (
    id bigint NOT NULL,
    source_config_id bigint,
    url_attribute character varying(256),
    category_name character varying(256),
    source_name character varying(256),
    source_url text,
    key_words text,
    news_url text NOT NULL,
    news_url_hash character(64) NOT NULL,
    title text NOT NULL,
    content text NOT NULL,
    publish_time_text text,
    published_at timestamp with time zone,
    fetched_at timestamp with time zone DEFAULT now() NOT NULL,
    run_id character varying(64) NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    status_cd character varying(16) DEFAULT 'VALID'::character varying NOT NULL,
    acquisition_mode character varying(16) DEFAULT 'PAGE'::character varying NOT NULL,
    search_provider character varying(64),
    matched_queries json DEFAULT '[]'::json NOT NULL,
    content_type character varying(32) DEFAULT 'ARTICLE_BODY'::character varying NOT NULL,
    CONSTRAINT ck_agent_news_article_content_type CHECK (((content_type)::text = ANY ((ARRAY['ARTICLE_BODY'::character varying, 'SEARCH_SNIPPET'::character varying])::text[]))),
    CONSTRAINT ck_agent_news_article_search_mode CHECK (((acquisition_mode)::text = ANY ((ARRAY['PAGE'::character varying, 'SEARCH'::character varying])::text[]))),
    CONSTRAINT ck_agent_news_article_status_cd CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE agent_news_article; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON TABLE agent_news_article IS '网页原文或联网搜索证据；同一新闻可被多个项目与总结引用';


--
-- Name: COLUMN agent_news_article.source_config_id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_article.source_config_id IS '原网站来源配置 ID；联网搜索时可为空';


--
-- Name: COLUMN agent_news_article.url_attribute; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_article.url_attribute IS '原来源分类字典 ID；新搜索记录置空，不用项目或分类复制原文';


--
-- Name: COLUMN agent_news_article.category_name; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_article.category_name IS '原文主分类或历史来源分类，可空；实际多分类关联由总结引用表达';


--
-- Name: COLUMN agent_news_article.source_url; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_article.source_url IS '真实来源入口 URL，可空；不以虚构地址代替';


--
-- Name: COLUMN agent_news_article.key_words; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_article.key_words IS '来源配置关键词快照，空值表示不额外过滤';


--
-- Name: COLUMN agent_news_article.news_url; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_article.news_url IS '真实新闻详情 URL；来自实际搜索结果或网页链接';


--
-- Name: COLUMN agent_news_article.news_url_hash; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_article.news_url_hash IS 'URL SHA-256；新 SEARCH 记录由应用规范化 URL 后计算，历史值不重算';


--
-- Name: COLUMN agent_news_article.content; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_article.content IS '实际取得的网页正文或搜索摘要；由 content_type 标识，不保存模型编造原文';


--
-- Name: COLUMN agent_news_article.publish_time_text; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_article.publish_time_text IS '网页原始发布时间文本，无法解析时仍保留';


--
-- Name: COLUMN agent_news_article.published_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_article.published_at IS '解析后的发布时间，未知时为空且不进入时间窗口总结';


--
-- Name: COLUMN agent_news_article.fetched_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_article.fetched_at IS '最近一次成功抓取并保存原文的时间';


--
-- Name: COLUMN agent_news_article.run_id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_article.run_id IS '最近一次保存此新闻的抓取批次';


--
-- Name: COLUMN agent_news_article.status_cd; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_article.status_cd IS '逻辑删除状态：VALID-有效，DELETED-已删除';


--
-- Name: COLUMN agent_news_article.acquisition_mode; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_article.acquisition_mode IS '采集方式：PAGE 网页抓取，SEARCH 联网搜索；历史及旧代码默认 PAGE';


--
-- Name: COLUMN agent_news_article.search_provider; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_article.search_provider IS '实际搜索供应商标识，例如 aliyun、baidu、zhipu；网页抓取可为空';


--
-- Name: COLUMN agent_news_article.matched_queries; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_article.matched_queries IS '实际命中的搜索词 JSON 字符串数组；由应用合并更新';


--
-- Name: COLUMN agent_news_article.content_type; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_article.content_type IS '证据类型：ARTICLE_BODY 网页正文，SEARCH_SNIPPET 搜索摘要';


--
-- Name: agent_news_article_id_seq; Type: SEQUENCE; Schema: agent_platform; Owner: -
--

CREATE SEQUENCE agent_news_article_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: agent_news_article_id_seq; Type: SEQUENCE OWNED BY; Schema: agent_platform; Owner: -
--

ALTER SEQUENCE agent_news_article_id_seq OWNED BY agent_news_article.id;


--
-- Name: agent_news_summary; Type: TABLE; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE TABLE agent_news_summary (
    id bigint NOT NULL,
    run_id character varying(64) NOT NULL,
    category_name character varying(256) NOT NULL,
    window_start timestamp with time zone NOT NULL,
    window_end timestamp with time zone NOT NULL,
    article_ids json DEFAULT '[]'::json NOT NULL,
    article_count integer DEFAULT 0 NOT NULL,
    source_count integer DEFAULT 0 NOT NULL,
    failed_source_count integer DEFAULT 0 NOT NULL,
    unknown_date_count integer DEFAULT 0 NOT NULL,
    summary_content text,
    status character varying(32) NOT NULL,
    error_code character varying(64),
    error_message text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    status_cd character varying(16) DEFAULT 'VALID'::character varying NOT NULL,
    project_id character varying(256),
    summary_scope character varying(16) DEFAULT 'LEGACY'::character varying NOT NULL,
    category_code character varying(64),
    search_query_count integer DEFAULT 0 NOT NULL,
    failed_query_count integer DEFAULT 0 NOT NULL,
    CONSTRAINT ck_agent_news_summary_scope CHECK (((((((summary_scope)::text = 'LEGACY'::text) AND (project_id IS NULL)) AND (category_code IS NULL)) OR ((((summary_scope)::text = 'MACRO'::text) AND (project_id IS NULL)) AND (category_code IS NOT NULL))) OR ((((summary_scope)::text = 'PROJECT'::text) AND (project_id IS NOT NULL)) AND (category_code IS NOT NULL)))),
    CONSTRAINT ck_agent_news_summary_status CHECK (((status)::text = ANY ((ARRAY['SUCCESS'::character varying, 'PARTIAL'::character varying, 'NO_DATA'::character varying, 'FAILED'::character varying])::text[]))),
    CONSTRAINT ck_agent_news_summary_status_cd CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE agent_news_summary; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON TABLE agent_news_summary IS '按批次、范围、项目及分类保存的详细分析；保留旧版 LEGACY 总结';


--
-- Name: COLUMN agent_news_summary.run_id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_summary.run_id IS '抓取和总结共用的批次标识';


--
-- Name: COLUMN agent_news_summary.category_name; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_summary.category_name IS '分类名称快照；旧版名称保留，新版与 category_code 对应';


--
-- Name: COLUMN agent_news_summary.article_ids; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_summary.article_ids IS '本次真正输入模型的原文主键 JSON 数组';


--
-- Name: COLUMN agent_news_summary.article_count; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_summary.article_count IS '本次真正输入模型的有效期内原文数量';


--
-- Name: COLUMN agent_news_summary.source_count; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_summary.source_count IS '本轮该分类配置来源数量';


--
-- Name: COLUMN agent_news_summary.failed_source_count; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_summary.failed_source_count IS '本轮该分类抓取失败来源数量';


--
-- Name: COLUMN agent_news_summary.unknown_date_count; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_summary.unknown_date_count IS '原文已保存但因发布时间未知而未进入窗口的数量';


--
-- Name: COLUMN agent_news_summary.summary_content; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_summary.summary_content IS '模型流式生成后保存的总结正文，无新闻时为空';


--
-- Name: COLUMN agent_news_summary.status; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_summary.status IS '业务终态：SUCCESS、PARTIAL、NO_DATA 或 FAILED';


--
-- Name: COLUMN agent_news_summary.status_cd; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_summary.status_cd IS '逻辑删除状态：VALID-有效，DELETED-已删除';


--
-- Name: COLUMN agent_news_summary.project_id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_summary.project_id IS '业务系统项目编码，不是自增主键；MACRO 和 LEGACY 为空';


--
-- Name: COLUMN agent_news_summary.summary_scope; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_summary.summary_scope IS '总结范围：LEGACY 旧版记录，MACRO 宏观，PROJECT 项目；新代码必须显式写入';


--
-- Name: COLUMN agent_news_summary.category_code; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_summary.category_code IS '新分类字典编码；历史 LEGACY 为空，不凭旧正文猜测新分类';


--
-- Name: COLUMN agent_news_summary.search_query_count; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_summary.search_query_count IS '本总结实际执行的检索查询数，与旧 source_count 网站数区分';


--
-- Name: COLUMN agent_news_summary.failed_query_count; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_news_summary.failed_query_count IS '本总结失败的检索查询数，不表示没有相关新闻';


--
-- Name: agent_news_summary_id_seq; Type: SEQUENCE; Schema: agent_platform; Owner: -
--

CREATE SEQUENCE agent_news_summary_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: agent_news_summary_id_seq; Type: SEQUENCE OWNED BY; Schema: agent_platform; Owner: -
--

ALTER SEQUENCE agent_news_summary_id_seq OWNED BY agent_news_summary.id;


--
-- Name: agent_project_news_brief; Type: TABLE; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE TABLE agent_project_news_brief (
    id bigint NOT NULL,
    run_id character varying(64) NOT NULL,
    project_id character varying(256) NOT NULL,
    project_name text NOT NULL,
    window_start timestamp with time zone NOT NULL,
    window_end timestamp with time zone NOT NULL,
    search_profile json DEFAULT '{}'::json NOT NULL,
    news_summary text,
    category_summary_ids json DEFAULT '[]'::json NOT NULL,
    risk_events json,
    article_ids json DEFAULT '[]'::json NOT NULL,
    search_query_count integer DEFAULT 0 NOT NULL,
    failed_query_count integer DEFAULT 0 NOT NULL,
    status character varying(32) NOT NULL,
    error_code character varying(64),
    error_message text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    status_cd character varying(16) DEFAULT 'VALID'::character varying NOT NULL,
    CONSTRAINT ck_agent_project_news_brief_status CHECK (((status)::text = ANY ((ARRAY['SUCCESS'::character varying, 'PARTIAL'::character varying, 'NO_DATA'::character varying, 'FAILED'::character varying])::text[]))),
    CONSTRAINT ck_agent_project_news_brief_status_cd CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE agent_project_news_brief; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON TABLE agent_project_news_brief IS '每批次每项目一份新闻概述与风险事件，供有项目查看权限的用户共用';


--
-- Name: COLUMN agent_project_news_brief.id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.id IS '项目简报自增主键';


--
-- Name: COLUMN agent_project_news_brief.run_id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.run_id IS '与原文、分类总结共用的生成批次标识';


--
-- Name: COLUMN agent_project_news_brief.project_id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.project_id IS '业务系统提供的项目编码，模型不得生成或改写';


--
-- Name: COLUMN agent_project_news_brief.project_name; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.project_name IS '本期项目名称快照';


--
-- Name: COLUMN agent_project_news_brief.window_start; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.window_start IS '检索分析窗口起点';


--
-- Name: COLUMN agent_project_news_brief.window_end; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.window_end IS '检索分析窗口终点，同时用于所属日期查询';


--
-- Name: COLUMN agent_project_news_brief.search_profile; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.search_profile IS '国别、关键名称、业务类型和实际查询词的 JSON 对象';


--
-- Name: COLUMN agent_project_news_brief.news_summary; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.news_summary IS '项目跨分类整体概述；失败或无数据时可空，不复制全部分类正文';


--
-- Name: COLUMN agent_project_news_brief.category_summary_ids; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.category_summary_ids IS '本项目本批次分类总结 ID 的 JSON 数组，由应用保证引用一致性';


--
-- Name: COLUMN agent_project_news_brief.risk_events; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.risk_events IS '风险事件 JSON 数组；未形成可靠结果用 SQL NULL，已完成但未发现事件用 []，同时结合 status';


--
-- Name: COLUMN agent_project_news_brief.article_ids; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.article_ids IS '概述和风险实际引用的新闻 ID JSON 数组';


--
-- Name: COLUMN agent_project_news_brief.search_query_count; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.search_query_count IS '本项目实际执行的检索查询数';


--
-- Name: COLUMN agent_project_news_brief.failed_query_count; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.failed_query_count IS '本项目失败的检索查询数';


--
-- Name: COLUMN agent_project_news_brief.status; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.status IS '业务终态 SUCCESS/PARTIAL/NO_DATA/FAILED，不承载任务执行中状态';


--
-- Name: COLUMN agent_project_news_brief.error_code; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.error_code IS '失败或覆盖不完整的错误码';


--
-- Name: COLUMN agent_project_news_brief.error_message; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.error_message IS '失败或覆盖不完整的原因，不保存凭证或完整模型响应';


--
-- Name: COLUMN agent_project_news_brief.created_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.created_at IS '创建时间';


--
-- Name: COLUMN agent_project_news_brief.updated_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.updated_at IS '更新时间；更新记录时由应用显式刷新';


--
-- Name: COLUMN agent_project_news_brief.status_cd; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN agent_project_news_brief.status_cd IS '逻辑删除状态 VALID/DELETED，与业务 status 区分';


--
-- Name: agent_project_news_brief_id_seq; Type: SEQUENCE; Schema: agent_platform; Owner: -
--

CREATE SEQUENCE agent_project_news_brief_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: agent_project_news_brief_id_seq; Type: SEQUENCE OWNED BY; Schema: agent_platform; Owner: -
--

ALTER SEQUENCE agent_project_news_brief_id_seq OWNED BY agent_project_news_brief.id;


--
-- Name: crm_customer; Type: TABLE; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE TABLE crm_customer (
    id bigint NOT NULL,
    customer_name character varying(500) NOT NULL,
    registration_no character varying(128),
    registration_country character varying(128),
    industry character varying(128),
    region character varying(256),
    legal_representative character varying(256),
    registered_capital numeric(24,4),
    capital_currency character varying(3),
    customer_status character varying(32),
    customer_category character varying(32),
    established_date date,
    expiry_date date,
    operating_term_note character varying(256),
    business_scope text,
    owner_user_id character varying(64),
    owner_name character varying(128),
    owner_department character varying(256),
    registration_source text,
    registration_synced_at timestamp with time zone,
    status_cd character varying(16) DEFAULT 'VALID'::character varying NOT NULL,
    created_by character varying(64),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_by character varying(64),
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT crm_customer_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE crm_customer; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON TABLE crm_customer IS '客户主表：基本资料与我方负责人';


--
-- Name: COLUMN crm_customer.id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.id IS '自增主键';


--
-- Name: COLUMN crm_customer.customer_name; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.customer_name IS '客户名称，支持境外企业及政府机构';


--
-- Name: COLUMN crm_customer.registration_no; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.registration_no IS '统一社会信用代码或境外登记号，不限定大陆 18 位编码';


--
-- Name: COLUMN crm_customer.registration_country; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.registration_country IS '登记国家或地区';


--
-- Name: COLUMN crm_customer.industry; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.industry IS '所属行业，可存现有字典编码';


--
-- Name: COLUMN crm_customer.region; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.region IS '所属地区，如东南亚';


--
-- Name: COLUMN crm_customer.legal_representative; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.legal_representative IS '法定代表人名称';


--
-- Name: COLUMN crm_customer.registered_capital; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.registered_capital IS '注册资本，按币种基本单位存储';


--
-- Name: COLUMN crm_customer.capital_currency; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.capital_currency IS '注册资本币种，如 CNY、USD';


--
-- Name: COLUMN crm_customer.customer_status; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.customer_status IS '客户业务状态，如 NORMAL 正常；不是逻辑删除状态';


--
-- Name: COLUMN crm_customer.customer_category; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.customer_category IS '客户分类，如 ENTERPRISE 企业、GOVERNMENT 政府机构';


--
-- Name: COLUMN crm_customer.established_date; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.established_date IS '成立日期，待同步时为空';


--
-- Name: COLUMN crm_customer.expiry_date; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.expiry_date IS '经营到期日期，长期或未知时为空，配合期限说明';


--
-- Name: COLUMN crm_customer.operating_term_note; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.operating_term_note IS '经营期限说明，如长期或待同步';


--
-- Name: COLUMN crm_customer.business_scope; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.business_scope IS '经营范围';


--
-- Name: COLUMN crm_customer.owner_user_id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.owner_user_id IS '我方主要负责人用户标识';


--
-- Name: COLUMN crm_customer.owner_name; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.owner_name IS '我方负责人姓名展示快照';


--
-- Name: COLUMN crm_customer.owner_department; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.owner_department IS '我方负责人部门展示快照';


--
-- Name: COLUMN crm_customer.registration_source; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.registration_source IS '工商登记信息来源';


--
-- Name: COLUMN crm_customer.registration_synced_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.registration_synced_at IS '最近一次工商信息同步时间';


--
-- Name: COLUMN crm_customer.status_cd; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.status_cd IS '逻辑删除状态：VALID 有效，DELETED 已删除；与业务状态独立';


--
-- Name: COLUMN crm_customer.created_by; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.created_by IS '创建人标识，引用现有用户体系';


--
-- Name: COLUMN crm_customer.created_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.created_at IS '创建时间';


--
-- Name: COLUMN crm_customer.updated_by; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.updated_by IS '最后更新人标识';


--
-- Name: COLUMN crm_customer.updated_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer.updated_at IS '最后更新时间；UPDATE 时由应用显式维护';


--
-- Name: crm_customer_bid_record; Type: TABLE; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE TABLE crm_customer_bid_record (
    id bigint NOT NULL,
    customer_id bigint NOT NULL,
    published_date date,
    record_type character varying(32),
    project_id character varying(128),
    project_name character varying(500) NOT NULL,
    amount numeric(24,4),
    currency character varying(3),
    amount_is_approximate boolean,
    amount_note character varying(256),
    participation_role character varying(128),
    data_source text,
    source_url text,
    status_cd character varying(16) DEFAULT 'VALID'::character varying NOT NULL,
    created_by character varying(64),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_by character varying(64),
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT crm_customer_bid_record_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE crm_customer_bid_record; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON TABLE crm_customer_bid_record IS '客户招投标及中标记录';


--
-- Name: COLUMN crm_customer_bid_record.id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.id IS '自增主键';


--
-- Name: COLUMN crm_customer_bid_record.customer_id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.customer_id IS '所属客户主键';


--
-- Name: COLUMN crm_customer_bid_record.published_date; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.published_date IS '发布日期';


--
-- Name: COLUMN crm_customer_bid_record.record_type; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.record_type IS 'TENDER 招标公告、AWARD 中标公告、CANDIDATE 中标候选';


--
-- Name: COLUMN crm_customer_bid_record.project_id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.project_id IS '已绑定内部项目的项目编码，公开项目未绑定时为空';


--
-- Name: COLUMN crm_customer_bid_record.project_name; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.project_name IS '公开项目名称，不要求已在内部建档';


--
-- Name: COLUMN crm_customer_bid_record.amount; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.amount IS '金额，币种基本单位，待披露时为空';


--
-- Name: COLUMN crm_customer_bid_record.currency; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.currency IS '币种，不能仅凭万元推断为人民币';


--
-- Name: COLUMN crm_customer_bid_record.amount_is_approximate; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.amount_is_approximate IS '金额是否约数';


--
-- Name: COLUMN crm_customer_bid_record.amount_note; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.amount_note IS '金额说明，如待披露';


--
-- Name: COLUMN crm_customer_bid_record.participation_role; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.participation_role IS '中标单位、投标候选、第一候选人等参与角色';


--
-- Name: COLUMN crm_customer_bid_record.data_source; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.data_source IS '信息来源';


--
-- Name: COLUMN crm_customer_bid_record.source_url; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.source_url IS '原公告链接';


--
-- Name: COLUMN crm_customer_bid_record.status_cd; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.status_cd IS '逻辑删除状态：VALID 有效，DELETED 已删除；与业务状态独立';


--
-- Name: COLUMN crm_customer_bid_record.created_by; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.created_by IS '创建人标识，引用现有用户体系';


--
-- Name: COLUMN crm_customer_bid_record.created_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.created_at IS '创建时间';


--
-- Name: COLUMN crm_customer_bid_record.updated_by; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.updated_by IS '最后更新人标识';


--
-- Name: COLUMN crm_customer_bid_record.updated_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_bid_record.updated_at IS '最后更新时间；UPDATE 时由应用显式维护';


--
-- Name: crm_customer_bid_record_id_seq; Type: SEQUENCE; Schema: agent_platform; Owner: -
--

CREATE SEQUENCE crm_customer_bid_record_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: crm_customer_bid_record_id_seq; Type: SEQUENCE OWNED BY; Schema: agent_platform; Owner: -
--

ALTER SEQUENCE crm_customer_bid_record_id_seq OWNED BY crm_customer_bid_record.id;


--
-- Name: crm_customer_contact; Type: TABLE; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE TABLE crm_customer_contact (
    id bigint NOT NULL,
    customer_id bigint NOT NULL,
    contact_name character varying(256) NOT NULL,
    job_title character varying(256),
    contact_details text,
    is_key_person boolean DEFAULT false NOT NULL,
    influence_role character varying(32),
    display_order integer DEFAULT 0 NOT NULL,
    status_cd character varying(16) DEFAULT 'VALID'::character varying NOT NULL,
    created_by character varying(64),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_by character varying(64),
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT crm_customer_contact_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE crm_customer_contact; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON TABLE crm_customer_contact IS '客户联系人：联系方式与画像主要领导共用';


--
-- Name: COLUMN crm_customer_contact.id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_contact.id IS '自增主键';


--
-- Name: COLUMN crm_customer_contact.customer_id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_contact.customer_id IS '所属客户主键';


--
-- Name: COLUMN crm_customer_contact.contact_name; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_contact.contact_name IS '联系人姓名';


--
-- Name: COLUMN crm_customer_contact.job_title; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_contact.job_title IS '职务，如董事长 / CFO';


--
-- Name: COLUMN crm_customer_contact.contact_details; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_contact.contact_details IS '联系方式原文，支持电话、邮箱等，待补充时为空';


--
-- Name: COLUMN crm_customer_contact.is_key_person; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_contact.is_key_person IS '是否在画像主要领导区域展示';


--
-- Name: COLUMN crm_customer_contact.influence_role; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_contact.influence_role IS '决策角色：DECISION_MAKER 决策人、INFLUENCER 影响人、EXECUTOR 执行人';


--
-- Name: COLUMN crm_customer_contact.display_order; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_contact.display_order IS '显示顺序';


--
-- Name: COLUMN crm_customer_contact.status_cd; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_contact.status_cd IS '逻辑删除状态：VALID 有效，DELETED 已删除；与业务状态独立';


--
-- Name: COLUMN crm_customer_contact.created_by; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_contact.created_by IS '创建人标识，引用现有用户体系';


--
-- Name: COLUMN crm_customer_contact.created_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_contact.created_at IS '创建时间';


--
-- Name: COLUMN crm_customer_contact.updated_by; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_contact.updated_by IS '最后更新人标识';


--
-- Name: COLUMN crm_customer_contact.updated_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_contact.updated_at IS '最后更新时间；UPDATE 时由应用显式维护';


--
-- Name: crm_customer_contact_id_seq; Type: SEQUENCE; Schema: agent_platform; Owner: -
--

CREATE SEQUENCE crm_customer_contact_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: crm_customer_contact_id_seq; Type: SEQUENCE OWNED BY; Schema: agent_platform; Owner: -
--

ALTER SEQUENCE crm_customer_contact_id_seq OWNED BY crm_customer_contact.id;


--
-- Name: crm_customer_financial; Type: TABLE; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE TABLE crm_customer_financial (
    id bigint NOT NULL,
    customer_id bigint NOT NULL,
    report_period character varying(64),
    period_end date,
    published_date date,
    currency character varying(3),
    revenue numeric(24,4),
    revenue_is_approximate boolean,
    total_profit numeric(24,4),
    profit_is_approximate boolean,
    total_assets numeric(24,4),
    assets_is_approximate boolean,
    data_source text,
    source_url text,
    disclosure_note text,
    status_cd character varying(16) DEFAULT 'VALID'::character varying NOT NULL,
    created_by character varying(64),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_by character varying(64),
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT crm_customer_financial_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE crm_customer_financial; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON TABLE crm_customer_financial IS '客户财务披露：按报告期保存，页面读取最近一期';


--
-- Name: COLUMN crm_customer_financial.id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.id IS '自增主键';


--
-- Name: COLUMN crm_customer_financial.customer_id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.customer_id IS '所属客户主键';


--
-- Name: COLUMN crm_customer_financial.report_period; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.report_period IS '报告期名称，如 2025 年报';


--
-- Name: COLUMN crm_customer_financial.period_end; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.period_end IS '报告期截止日期';


--
-- Name: COLUMN crm_customer_financial.published_date; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.published_date IS '财务数据披露日期';


--
-- Name: COLUMN crm_customer_financial.currency; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.currency IS '三个金额共同使用的币种，如 USD';


--
-- Name: COLUMN crm_customer_financial.revenue; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.revenue IS '营业收入，币种基本单位；8600 万美元存 86000000';


--
-- Name: COLUMN crm_customer_financial.revenue_is_approximate; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.revenue_is_approximate IS '营业收入是否约数，未知时为空';


--
-- Name: COLUMN crm_customer_financial.total_profit; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.total_profit IS '利润总额，币种基本单位，允许负数';


--
-- Name: COLUMN crm_customer_financial.profit_is_approximate; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.profit_is_approximate IS '利润总额是否约数，未知时为空';


--
-- Name: COLUMN crm_customer_financial.total_assets; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.total_assets IS '期末总资产，币种基本单位；2.4 亿美元存 240000000';


--
-- Name: COLUMN crm_customer_financial.assets_is_approximate; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.assets_is_approximate IS '期末总资产是否约数，未知时为空';


--
-- Name: COLUMN crm_customer_financial.data_source; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.data_source IS '数据来源，如年报、公开披露或外部工商信息';


--
-- Name: COLUMN crm_customer_financial.source_url; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.source_url IS '原始公开信息链接';


--
-- Name: COLUMN crm_customer_financial.disclosure_note; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.disclosure_note IS '披露口径、报告范围及缺失说明';


--
-- Name: COLUMN crm_customer_financial.status_cd; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.status_cd IS '逻辑删除状态：VALID 有效，DELETED 已删除；与业务状态独立';


--
-- Name: COLUMN crm_customer_financial.created_by; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.created_by IS '创建人标识，引用现有用户体系';


--
-- Name: COLUMN crm_customer_financial.created_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.created_at IS '创建时间';


--
-- Name: COLUMN crm_customer_financial.updated_by; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.updated_by IS '最后更新人标识';


--
-- Name: COLUMN crm_customer_financial.updated_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_financial.updated_at IS '最后更新时间；UPDATE 时由应用显式维护';


--
-- Name: crm_customer_financial_id_seq; Type: SEQUENCE; Schema: agent_platform; Owner: -
--

CREATE SEQUENCE crm_customer_financial_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: crm_customer_financial_id_seq; Type: SEQUENCE OWNED BY; Schema: agent_platform; Owner: -
--

ALTER SEQUENCE crm_customer_financial_id_seq OWNED BY crm_customer_financial.id;


--
-- Name: crm_customer_id_seq; Type: SEQUENCE; Schema: agent_platform; Owner: -
--

CREATE SEQUENCE crm_customer_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: crm_customer_id_seq; Type: SEQUENCE OWNED BY; Schema: agent_platform; Owner: -
--

ALTER SEQUENCE crm_customer_id_seq OWNED BY crm_customer.id;


--
-- Name: crm_customer_litigation; Type: TABLE; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE TABLE crm_customer_litigation (
    id bigint NOT NULL,
    customer_id bigint NOT NULL,
    record_date date,
    record_date_type character varying(32),
    case_no character varying(256),
    case_no_note text,
    party_role character varying(64),
    case_type character varying(64),
    case_cause text,
    case_status character varying(64),
    risk_level character varying(16),
    data_source text,
    source_url text,
    status_cd character varying(16) DEFAULT 'VALID'::character varying NOT NULL,
    created_by character varying(64),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_by character varying(64),
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT crm_customer_litigation_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE crm_customer_litigation; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON TABLE crm_customer_litigation IS '客户司法涉诉记录';


--
-- Name: COLUMN crm_customer_litigation.id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.id IS '自增主键';


--
-- Name: COLUMN crm_customer_litigation.customer_id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.customer_id IS '所属客户主键';


--
-- Name: COLUMN crm_customer_litigation.record_date; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.record_date IS '立案或披露日期';


--
-- Name: COLUMN crm_customer_litigation.record_date_type; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.record_date_type IS '日期口径：FILING 立案、DISCLOSURE 披露、UNKNOWN 未明确';


--
-- Name: COLUMN crm_customer_litigation.case_no; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.case_no IS '正式案号，待核验或补充时为空';


--
-- Name: COLUMN crm_customer_litigation.case_no_note; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.case_no_note IS '案号说明或待核验原文';


--
-- Name: COLUMN crm_customer_litigation.party_role; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.party_role IS '主体身份，如申请人、被告、被执行人';


--
-- Name: COLUMN crm_customer_litigation.case_type; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.case_type IS '案件类型，如商事仲裁、民事诉讼、执行案件';


--
-- Name: COLUMN crm_customer_litigation.case_cause; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.case_cause IS '案由';


--
-- Name: COLUMN crm_customer_litigation.case_status; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.case_status IS '案件业务状态，如已和解、执行完毕、已履行';


--
-- Name: COLUMN crm_customer_litigation.risk_level; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.risk_level IS '风险等级：LOW、MEDIUM、HIGH';


--
-- Name: COLUMN crm_customer_litigation.data_source; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.data_source IS '信息来源';


--
-- Name: COLUMN crm_customer_litigation.source_url; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.source_url IS '原始公开司法信息链接';


--
-- Name: COLUMN crm_customer_litigation.status_cd; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.status_cd IS '逻辑删除状态：VALID 有效，DELETED 已删除；与业务状态独立';


--
-- Name: COLUMN crm_customer_litigation.created_by; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.created_by IS '创建人标识，引用现有用户体系';


--
-- Name: COLUMN crm_customer_litigation.created_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.created_at IS '创建时间';


--
-- Name: COLUMN crm_customer_litigation.updated_by; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.updated_by IS '最后更新人标识';


--
-- Name: COLUMN crm_customer_litigation.updated_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_litigation.updated_at IS '最后更新时间；UPDATE 时由应用显式维护';


--
-- Name: crm_customer_litigation_id_seq; Type: SEQUENCE; Schema: agent_platform; Owner: -
--

CREATE SEQUENCE crm_customer_litigation_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: crm_customer_litigation_id_seq; Type: SEQUENCE OWNED BY; Schema: agent_platform; Owner: -
--

ALTER SEQUENCE crm_customer_litigation_id_seq OWNED BY crm_customer_litigation.id;


--
-- Name: crm_customer_profile; Type: TABLE; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE TABLE crm_customer_profile (
    customer_id bigint NOT NULL,
    history_summary text,
    core_business text,
    core_resources text,
    competitive_position text,
    cooperation_summary text,
    positive_news_summary text,
    negative_news_summary text,
    news_source text,
    news_observed_at timestamp with time zone,
    actual_controller_name character varying(500),
    combined_control_ratio numeric(9,6),
    control_source text,
    control_observed_at timestamp with time zone,
    listing_status character varying(32),
    listing_market character varying(256),
    security_code character varying(64),
    listing_disclosure text,
    profile_source text,
    profile_observed_at timestamp with time zone,
    status_cd character varying(16) DEFAULT 'VALID'::character varying NOT NULL,
    created_by character varying(64),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_by character varying(64),
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT crm_customer_profile_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE crm_customer_profile; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON TABLE crm_customer_profile IS '客户画像：文字摘要、合作背景、实控结论及上市信息';


--
-- Name: COLUMN crm_customer_profile.customer_id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.customer_id IS '客户主键，同时为画像主键；每个客户一份当前画像';


--
-- Name: COLUMN crm_customer_profile.history_summary; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.history_summary IS '行业背景：历史沿革';


--
-- Name: COLUMN crm_customer_profile.core_business; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.core_business IS '行业背景：核心业务';


--
-- Name: COLUMN crm_customer_profile.core_resources; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.core_resources IS '行业背景：核心资源';


--
-- Name: COLUMN crm_customer_profile.competitive_position; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.competitive_position IS '行业背景：行业竞争地位';


--
-- Name: COLUMN crm_customer_profile.cooperation_summary; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.cooperation_summary IS '合作背景原文，含年限、合同数量、年度金额和后续重点';


--
-- Name: COLUMN crm_customer_profile.positive_news_summary; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.positive_news_summary IS '新闻舆情：正面信息摘要';


--
-- Name: COLUMN crm_customer_profile.negative_news_summary; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.negative_news_summary IS '新闻舆情：负面信息摘要；尚未查询与未发现负面应区分';


--
-- Name: COLUMN crm_customer_profile.news_source; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.news_source IS '舆情摘要来源及说明';


--
-- Name: COLUMN crm_customer_profile.news_observed_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.news_observed_at IS '舆情信息截至时间';


--
-- Name: COLUMN crm_customer_profile.actual_controller_name; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.actual_controller_name IS '披露的实际控制人名称，不根据持股比例自动推导';


--
-- Name: COLUMN crm_customer_profile.combined_control_ratio; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.combined_control_ratio IS '披露的综合控制比例，62 表示 62%';


--
-- Name: COLUMN crm_customer_profile.control_source; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.control_source IS '实控结论及综合控制比例的披露来源与口径';


--
-- Name: COLUMN crm_customer_profile.control_observed_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.control_observed_at IS '实际控制人信息截至时间';


--
-- Name: COLUMN crm_customer_profile.listing_status; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.listing_status IS '上市状态：LISTED、UNLISTED、UNKNOWN';


--
-- Name: COLUMN crm_customer_profile.listing_market; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.listing_market IS '上市市场，截图只需单一当前上市信息';


--
-- Name: COLUMN crm_customer_profile.security_code; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.security_code IS '证券代码，未上市时为空，不存字符串无';


--
-- Name: COLUMN crm_customer_profile.listing_disclosure; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.listing_disclosure IS '上市披露说明';


--
-- Name: COLUMN crm_customer_profile.profile_source; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.profile_source IS '画像综合信息来源';


--
-- Name: COLUMN crm_customer_profile.profile_observed_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.profile_observed_at IS '画像信息截至时间';


--
-- Name: COLUMN crm_customer_profile.status_cd; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.status_cd IS '逻辑删除状态：VALID 有效，DELETED 已删除；与业务状态独立';


--
-- Name: COLUMN crm_customer_profile.created_by; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.created_by IS '创建人标识，引用现有用户体系';


--
-- Name: COLUMN crm_customer_profile.created_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.created_at IS '创建时间';


--
-- Name: COLUMN crm_customer_profile.updated_by; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.updated_by IS '最后更新人标识';


--
-- Name: COLUMN crm_customer_profile.updated_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_profile.updated_at IS '最后更新时间；UPDATE 时由应用显式维护';


--
-- Name: crm_customer_relation; Type: TABLE; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE TABLE crm_customer_relation (
    id bigint NOT NULL,
    customer_id bigint NOT NULL,
    view_type character varying(32),
    chain_key character varying(64),
    sequence_no integer DEFAULT 0 NOT NULL,
    from_entity_type character varying(32),
    from_entity_key character varying(128),
    from_entity_name character varying(500) NOT NULL,
    to_entity_type character varying(32),
    to_entity_key character varying(128),
    to_entity_name character varying(500) NOT NULL,
    relation_type character varying(32),
    relation_title character varying(256),
    ownership_ratio numeric(9,6),
    data_source text,
    observed_at timestamp with time zone,
    status_cd character varying(16) DEFAULT 'VALID'::character varying NOT NULL,
    created_by character varying(64),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_by character varying(64),
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT crm_customer_relation_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE crm_customer_relation; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON TABLE crm_customer_relation IS '客户企业关系：企业图谱与控制链有向边';


--
-- Name: COLUMN crm_customer_relation.id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.id IS '自增主键';


--
-- Name: COLUMN crm_customer_relation.customer_id; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.customer_id IS '所属客户主键';


--
-- Name: COLUMN crm_customer_relation.view_type; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.view_type IS '展示区域：ENTERPRISE_GRAPH 企业图谱、CONTROL_CHAIN 控制链';


--
-- Name: COLUMN crm_customer_relation.chain_key; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.chain_key IS '同一控制路径分组标识，普通图谱关系可为空';


--
-- Name: COLUMN crm_customer_relation.sequence_no; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.sequence_no IS '控制路径边顺序或图谱显示顺序';


--
-- Name: COLUMN crm_customer_relation.from_entity_type; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.from_entity_type IS '起点类型：ORGANIZATION、PERSON、INTERNAL_USER';


--
-- Name: COLUMN crm_customer_relation.from_entity_key; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.from_entity_key IS '起点稳定来源标识，无来源时可分配本地业务标识，不按姓名合并节点';


--
-- Name: COLUMN crm_customer_relation.from_entity_name; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.from_entity_name IS '起点名称，如股东、上层控股公司';


--
-- Name: COLUMN crm_customer_relation.to_entity_type; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.to_entity_type IS '终点类型，如 ORGANIZATION、PERSON';


--
-- Name: COLUMN crm_customer_relation.to_entity_key; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.to_entity_key IS '终点稳定标识，相邻控制链边用同一节点标识';


--
-- Name: COLUMN crm_customer_relation.to_entity_name; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.to_entity_name IS '终点名称，如被投资企业';


--
-- Name: COLUMN crm_customer_relation.relation_type; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.relation_type IS '关系类型：SHAREHOLDER、BENEFICIAL_OWNER、EXECUTIVE、LEGAL_REPRESENTATIVE、ACTUAL_CONTROLLER、OUR_CONTACT';


--
-- Name: COLUMN crm_customer_relation.relation_title; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.relation_title IS '补充说明，如董事';


--
-- Name: COLUMN crm_customer_relation.ownership_ratio; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.ownership_ratio IS '本条持股边比例，62 表示 62%，非持股关系为空';


--
-- Name: COLUMN crm_customer_relation.data_source; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.data_source IS '该关系来源及统计口径';


--
-- Name: COLUMN crm_customer_relation.observed_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.observed_at IS '关系信息截至时间';


--
-- Name: COLUMN crm_customer_relation.status_cd; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.status_cd IS '逻辑删除状态：VALID 有效，DELETED 已删除；与业务状态独立';


--
-- Name: COLUMN crm_customer_relation.created_by; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.created_by IS '创建人标识，引用现有用户体系';


--
-- Name: COLUMN crm_customer_relation.created_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.created_at IS '创建时间';


--
-- Name: COLUMN crm_customer_relation.updated_by; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.updated_by IS '最后更新人标识';


--
-- Name: COLUMN crm_customer_relation.updated_at; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON COLUMN crm_customer_relation.updated_at IS '最后更新时间；UPDATE 时由应用显式维护';


--
-- Name: crm_customer_relation_id_seq; Type: SEQUENCE; Schema: agent_platform; Owner: -
--

CREATE SEQUENCE crm_customer_relation_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: crm_customer_relation_id_seq; Type: SEQUENCE OWNED BY; Schema: agent_platform; Owner: -
--

ALTER SEQUENCE crm_customer_relation_id_seq OWNED BY crm_customer_relation.id;


--
-- Name: id; Type: DEFAULT; Schema: agent_platform; Owner: -
--

ALTER TABLE ONLY agent_news_article ALTER COLUMN id SET DEFAULT nextval('agent_news_article_id_seq'::regclass);


--
-- Name: id; Type: DEFAULT; Schema: agent_platform; Owner: -
--

ALTER TABLE ONLY agent_news_summary ALTER COLUMN id SET DEFAULT nextval('agent_news_summary_id_seq'::regclass);


--
-- Name: id; Type: DEFAULT; Schema: agent_platform; Owner: -
--

ALTER TABLE ONLY agent_project_news_brief ALTER COLUMN id SET DEFAULT nextval('agent_project_news_brief_id_seq'::regclass);


--
-- Name: id; Type: DEFAULT; Schema: agent_platform; Owner: -
--

ALTER TABLE ONLY crm_customer ALTER COLUMN id SET DEFAULT nextval('crm_customer_id_seq'::regclass);


--
-- Name: id; Type: DEFAULT; Schema: agent_platform; Owner: -
--

ALTER TABLE ONLY crm_customer_bid_record ALTER COLUMN id SET DEFAULT nextval('crm_customer_bid_record_id_seq'::regclass);


--
-- Name: id; Type: DEFAULT; Schema: agent_platform; Owner: -
--

ALTER TABLE ONLY crm_customer_contact ALTER COLUMN id SET DEFAULT nextval('crm_customer_contact_id_seq'::regclass);


--
-- Name: id; Type: DEFAULT; Schema: agent_platform; Owner: -
--

ALTER TABLE ONLY crm_customer_financial ALTER COLUMN id SET DEFAULT nextval('crm_customer_financial_id_seq'::regclass);


--
-- Name: id; Type: DEFAULT; Schema: agent_platform; Owner: -
--

ALTER TABLE ONLY crm_customer_litigation ALTER COLUMN id SET DEFAULT nextval('crm_customer_litigation_id_seq'::regclass);


--
-- Name: id; Type: DEFAULT; Schema: agent_platform; Owner: -
--

ALTER TABLE ONLY crm_customer_relation ALTER COLUMN id SET DEFAULT nextval('crm_customer_relation_id_seq'::regclass);


--
-- Name: agent_news_article_pkey; Type: CONSTRAINT; Schema: agent_platform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY agent_news_article
    ADD CONSTRAINT agent_news_article_pkey PRIMARY KEY (id);


--
-- Name: agent_news_summary_pkey; Type: CONSTRAINT; Schema: agent_platform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY agent_news_summary
    ADD CONSTRAINT agent_news_summary_pkey PRIMARY KEY (id);


--
-- Name: agent_project_news_brief_pkey; Type: CONSTRAINT; Schema: agent_platform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY agent_project_news_brief
    ADD CONSTRAINT agent_project_news_brief_pkey PRIMARY KEY (id);


--
-- Name: crm_customer_bid_record_pkey; Type: CONSTRAINT; Schema: agent_platform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY crm_customer_bid_record
    ADD CONSTRAINT crm_customer_bid_record_pkey PRIMARY KEY (id);


--
-- Name: crm_customer_contact_pkey; Type: CONSTRAINT; Schema: agent_platform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY crm_customer_contact
    ADD CONSTRAINT crm_customer_contact_pkey PRIMARY KEY (id);


--
-- Name: crm_customer_financial_pkey; Type: CONSTRAINT; Schema: agent_platform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY crm_customer_financial
    ADD CONSTRAINT crm_customer_financial_pkey PRIMARY KEY (id);


--
-- Name: crm_customer_litigation_pkey; Type: CONSTRAINT; Schema: agent_platform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY crm_customer_litigation
    ADD CONSTRAINT crm_customer_litigation_pkey PRIMARY KEY (id);


--
-- Name: crm_customer_pkey; Type: CONSTRAINT; Schema: agent_platform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY crm_customer
    ADD CONSTRAINT crm_customer_pkey PRIMARY KEY (id);


--
-- Name: crm_customer_profile_pkey; Type: CONSTRAINT; Schema: agent_platform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY crm_customer_profile
    ADD CONSTRAINT crm_customer_profile_pkey PRIMARY KEY (customer_id);


--
-- Name: crm_customer_relation_pkey; Type: CONSTRAINT; Schema: agent_platform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY crm_customer_relation
    ADD CONSTRAINT crm_customer_relation_pkey PRIMARY KEY (id);


--
-- Name: idx_agent_news_article_category_time; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE INDEX idx_agent_news_article_category_time ON agent_news_article USING btree (category_name, published_at, id) WHERE ((status_cd)::text = 'VALID'::text);


--
-- Name: INDEX idx_agent_news_article_category_time; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON INDEX idx_agent_news_article_category_time IS '按分类和发布时间稳定读取总结窗口内全部有效原文';


--
-- Name: idx_agent_news_summary_category_window; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE INDEX idx_agent_news_summary_category_window ON agent_news_summary USING btree (category_name, window_end, id) WHERE ((status_cd)::text = 'VALID'::text);


--
-- Name: INDEX idx_agent_news_summary_category_window; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON INDEX idx_agent_news_summary_category_window IS '按分类和窗口结束时间查询总结记录';


--
-- Name: idx_agent_news_summary_macro_window; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE INDEX idx_agent_news_summary_macro_window ON agent_news_summary USING btree (window_end, category_code, id) WHERE (((status_cd)::text = 'VALID'::text) AND ((summary_scope)::text = 'MACRO'::text));


--
-- Name: INDEX idx_agent_news_summary_macro_window; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON INDEX idx_agent_news_summary_macro_window IS '按日期和分类查询有效宏观总结';


--
-- Name: idx_agent_news_summary_project_window; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE INDEX idx_agent_news_summary_project_window ON agent_news_summary USING btree (project_id, window_end, id) WHERE (((status_cd)::text = 'VALID'::text) AND ((summary_scope)::text = 'PROJECT'::text));


--
-- Name: INDEX idx_agent_news_summary_project_window; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON INDEX idx_agent_news_summary_project_window IS '按项目与时间窗口查询有效分类总结';


--
-- Name: idx_agent_project_news_brief_project_window; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE INDEX idx_agent_project_news_brief_project_window ON agent_project_news_brief USING btree (project_id, window_end, id) WHERE ((status_cd)::text = 'VALID'::text);


--
-- Name: INDEX idx_agent_project_news_brief_project_window; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON INDEX idx_agent_project_news_brief_project_window IS '按授权项目编码与时间窗口查询有效简报';


--
-- Name: idx_crm_bid_customer; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE INDEX idx_crm_bid_customer ON crm_customer_bid_record USING btree (customer_id, published_date DESC NULLS LAST, id DESC) WHERE ((status_cd)::text = 'VALID'::text);


--
-- Name: idx_crm_contact_customer; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE INDEX idx_crm_contact_customer ON crm_customer_contact USING btree (customer_id, display_order, id) WHERE ((status_cd)::text = 'VALID'::text);


--
-- Name: idx_crm_customer_owner; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE INDEX idx_crm_customer_owner ON crm_customer USING btree (owner_user_id) WHERE ((status_cd)::text = 'VALID'::text);


--
-- Name: idx_crm_customer_registration; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE INDEX idx_crm_customer_registration ON crm_customer USING btree (registration_no) WHERE ((status_cd)::text = 'VALID'::text);


--
-- Name: idx_crm_financial_customer; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE INDEX idx_crm_financial_customer ON crm_customer_financial USING btree (customer_id, period_end DESC NULLS LAST, published_date DESC NULLS LAST, id DESC) WHERE ((status_cd)::text = 'VALID'::text);


--
-- Name: idx_crm_litigation_customer; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE INDEX idx_crm_litigation_customer ON crm_customer_litigation USING btree (customer_id, record_date DESC NULLS LAST, id DESC) WHERE ((status_cd)::text = 'VALID'::text);


--
-- Name: idx_crm_relation_customer; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE INDEX idx_crm_relation_customer ON crm_customer_relation USING btree (customer_id, view_type, chain_key, sequence_no, id) WHERE ((status_cd)::text = 'VALID'::text);


--
-- Name: uq_agent_news_article_category_url; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE UNIQUE INDEX uq_agent_news_article_category_url ON agent_news_article USING btree (url_attribute, news_url_hash) WHERE ((status_cd)::text = 'VALID'::text);


--
-- Name: INDEX uq_agent_news_article_category_url; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON INDEX uq_agent_news_article_category_url IS '有效原文按原始分类 ID 和新闻 URL SHA-256 去重';


--
-- Name: uq_agent_news_article_search_url; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE UNIQUE INDEX uq_agent_news_article_search_url ON agent_news_article USING btree (news_url_hash) WHERE (((status_cd)::text = 'VALID'::text) AND ((acquisition_mode)::text = 'SEARCH'::text));


--
-- Name: INDEX uq_agent_news_article_search_url; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON INDEX uq_agent_news_article_search_url IS '新 SEARCH 原文跨查询按 URL 哈希去重；不重算或删除历史 PAGE 原文';


--
-- Name: uq_agent_news_summary_legacy; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE UNIQUE INDEX uq_agent_news_summary_legacy ON agent_news_summary USING btree (run_id, category_name) WHERE (((status_cd)::text = 'VALID'::text) AND ((summary_scope)::text = 'LEGACY'::text));


--
-- Name: INDEX uq_agent_news_summary_legacy; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON INDEX uq_agent_news_summary_legacy IS '旧版总结沿用每批次每分类一条有效记录';


--
-- Name: uq_agent_news_summary_macro; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE UNIQUE INDEX uq_agent_news_summary_macro ON agent_news_summary USING btree (run_id, category_code) WHERE (((status_cd)::text = 'VALID'::text) AND ((summary_scope)::text = 'MACRO'::text));


--
-- Name: INDEX uq_agent_news_summary_macro; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON INDEX uq_agent_news_summary_macro IS '宏观总结每批次每分类一条，不依赖空项目编码的唯一性';


--
-- Name: uq_agent_news_summary_project; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE UNIQUE INDEX uq_agent_news_summary_project ON agent_news_summary USING btree (run_id, project_id, category_code) WHERE (((status_cd)::text = 'VALID'::text) AND ((summary_scope)::text = 'PROJECT'::text));


--
-- Name: INDEX uq_agent_news_summary_project; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON INDEX uq_agent_news_summary_project IS '项目分类总结每批次每项目每分类一条';


--
-- Name: uq_agent_project_news_brief_run_project; Type: INDEX; Schema: agent_platform; Owner: -; Tablespace: 
--

CREATE UNIQUE INDEX uq_agent_project_news_brief_run_project ON agent_project_news_brief USING btree (run_id, project_id) WHERE ((status_cd)::text = 'VALID'::text);


--
-- Name: INDEX uq_agent_project_news_brief_run_project; Type: COMMENT; Schema: agent_platform; Owner: -
--

COMMENT ON INDEX uq_agent_project_news_brief_run_project IS '每批次每项目一份有效简报，不按用户复制';


--
-- Name: crm_customer_bid_record_customer_id_fkey; Type: FK CONSTRAINT; Schema: agent_platform; Owner: -
--

ALTER TABLE ONLY crm_customer_bid_record
    ADD CONSTRAINT crm_customer_bid_record_customer_id_fkey FOREIGN KEY (customer_id) REFERENCES crm_customer(id);


--
-- Name: crm_customer_contact_customer_id_fkey; Type: FK CONSTRAINT; Schema: agent_platform; Owner: -
--

ALTER TABLE ONLY crm_customer_contact
    ADD CONSTRAINT crm_customer_contact_customer_id_fkey FOREIGN KEY (customer_id) REFERENCES crm_customer(id);


--
-- Name: crm_customer_financial_customer_id_fkey; Type: FK CONSTRAINT; Schema: agent_platform; Owner: -
--

ALTER TABLE ONLY crm_customer_financial
    ADD CONSTRAINT crm_customer_financial_customer_id_fkey FOREIGN KEY (customer_id) REFERENCES crm_customer(id);


--
-- Name: crm_customer_litigation_customer_id_fkey; Type: FK CONSTRAINT; Schema: agent_platform; Owner: -
--

ALTER TABLE ONLY crm_customer_litigation
    ADD CONSTRAINT crm_customer_litigation_customer_id_fkey FOREIGN KEY (customer_id) REFERENCES crm_customer(id);


--
-- Name: crm_customer_profile_customer_id_fkey; Type: FK CONSTRAINT; Schema: agent_platform; Owner: -
--

ALTER TABLE ONLY crm_customer_profile
    ADD CONSTRAINT crm_customer_profile_customer_id_fkey FOREIGN KEY (customer_id) REFERENCES crm_customer(id);


--
-- Name: crm_customer_relation_customer_id_fkey; Type: FK CONSTRAINT; Schema: agent_platform; Owner: -
--

ALTER TABLE ONLY crm_customer_relation
    ADD CONSTRAINT crm_customer_relation_customer_id_fkey FOREIGN KEY (customer_id) REFERENCES crm_customer(id);


--
-- PostgreSQL database dump complete
--

