import asyncio
from contextlib import asynccontextmanager
import logging

from sqlalchemy import text
from sqlalchemy.exc import SQLAlchemyError

from repository.bootstrap import lock
from service.local_session import SessionError


def default_local_job_processor(*, vectors=None, docling_settings=None, file_storage=None):
    """构造接入多策略分块、Docling 解析与 S3/DB 文件读取的默认知识库任务处理器。"""
    from service.local_knowledge_index import process_local_job

    def _process(engine, job_id):
        return process_local_job(
            engine, job_id, vectors=vectors, docling_settings=docling_settings, file_storage=file_storage
        )

    return _process


def run_queued_jobs(engine, process_job, *, lease_seconds=60, memory_job_runner=None):
    with engine.connect() as db:
        ids = db.execute(text("""SELECT id FROM newplatform.kb_job WHERE status_cd='VALID'
            AND operation IN ('INDEX','DELETE_INDEX') AND (
                job_status='QUEUED' OR job_status='RUNNING'
                  AND updated_at <= clock_timestamp()-make_interval(secs => :lease))
            ORDER BY created_at,id LIMIT 16"""), {'lease': lease_seconds}).scalars().all()
    for identifier in ids:
        # Hold the session lock across commit and adapter calls, including on slow jobs.
        key = 'knowledge-worker:' + identifier
        with engine.connect() as guard:
            acquired = guard.execute(text('SELECT pg_try_advisory_lock(hashtextextended(:key,0))'),
                                     {'key': key}).scalar_one()
            guard.commit()
            if not acquired:
                continue
            try:
                with guard.begin():
                    claimed = guard.execute(text("""
                        UPDATE newplatform.kb_job SET job_status='RUNNING',stage='START',
                          attempts=attempts+1,row_version=row_version+1,updated_at=clock_timestamp(),
                          updated_stage_at=clock_timestamp(),source_updated_at_text=NULL
                        WHERE id=:id AND status_cd='VALID' AND (
                          job_status='QUEUED' OR job_status='RUNNING'
                            AND updated_at<=clock_timestamp()-make_interval(secs => :lease))
                        RETURNING document_id
                    """), {'id': identifier, 'lease': lease_seconds}).scalar()
                    if claimed:
                        guard.execute(text("""UPDATE newplatform.kb_document SET document_status='RUNNING',
                          row_version=row_version+1,updated_at=now()
                          WHERE id=:doc AND latest_job_id=:id AND status_cd='VALID'
                        """), {'id': identifier, 'doc': claimed})
                if not claimed:
                    continue
                try:
                    process_job(engine, identifier)
                except (SessionError, SQLAlchemyError) as exc:
                    code = exc.code if isinstance(exc, SessionError) else 'INDEX_STORAGE_FAILED'
                    msg = (exc.message or '知识任务处理失败') if isinstance(exc, SessionError) else '知识任务处理失败'
                    with guard.begin():
                        lock(guard, 'knowledge-document:' + claimed)
                        changed = guard.execute(text("""
                            UPDATE newplatform.kb_job SET job_status='FAILED',stage='FAILED',
                                error_code=:code,error_message=:msg,row_version=row_version+1,
                                source_updated_at_text=NULL,updated_stage_at=now(),updated_at=now()
                            WHERE id=:id AND job_status='RUNNING' RETURNING id
                        """), {'id': identifier, 'code': code, 'msg': msg}).scalar()
                        if changed:
                            guard.execute(text("""
                                UPDATE newplatform.kb_document SET document_status='FAILED',error_code=:code,
                                    error_message=:msg,row_version=row_version+1,updated_at=now()
                                WHERE id=:document AND latest_job_id=:id AND status_cd='VALID'
                            """), {'id': identifier, 'document': claimed, 'code': code, 'msg': msg})
            finally:
                guard.execute(text('SELECT pg_advisory_unlock(hashtextextended(:key,0))'), {'key': key})
                guard.commit()
    if memory_job_runner is not None:
        try:
            memory_job_runner(engine)
        except Exception as exc:
            logging.getLogger(__name__).warning('个人记忆向量化任务执行失败 errorType=%s', type(exc).__name__)


def worker_lifespan(engine, process_job, *, memory_job_runner=None, startup_hook=None):
    @asynccontextmanager
    async def lifespan(_app):
        if startup_hook is not None:
            try:
                await asyncio.to_thread(startup_hook)
            except Exception as exc:
                logging.getLogger(__name__).warning('知识任务启动恢复失败 errorType=%s', type(exc).__name__)
        shutdown = asyncio.Event()

        async def poll():
            while not shutdown.is_set():
                try:
                    await asyncio.to_thread(
                        run_queued_jobs,
                        engine,
                        process_job,
                        memory_job_runner=memory_job_runner,
                    )
                except SQLAlchemyError as exc:
                    logging.getLogger(__name__).warning('知识任务轮询失败 errorType=%s', type(exc).__name__)
                try:
                    await asyncio.wait_for(shutdown.wait(), timeout=0.25)
                except TimeoutError:
                    pass

        worker = asyncio.create_task(poll())
        try:
            yield
        finally:
            shutdown.set()
            await worker
    return lifespan

