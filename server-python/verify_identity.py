"""在现有本地开发库只读核验身份 ORM。"""

from sqlalchemy import select, text
from sqlalchemy.orm import Session

from main import local_database
from repository.identity import IdentityRepository, LoginSession


def verify() -> None:
    engine, _, _ = local_database()
    try:
        with Session(engine) as session:
            session.execute(text('SET TRANSACTION READ ONLY'))
            repository = IdentityRepository(session)
            # 使用现有本地开发账号，避免读取或输出其他人员资料。
            user = repository.find_user_profile('star')
            assert user is not None and user.id == 'star' and user.profile_source == 'LOCAL'
            assert repository.find_user_profile('migration-verification-missing') is None
            for status in ('VALID', 'DELETED'):
                digest = session.scalar(select(LoginSession.id).where(
                    LoginSession.user_id == user.id,
                    LoginSession.status_cd == status,
                ).limit(1))
                if digest is None:
                    print(f'缺少 {status} 会话样本，跳过该项')
                    continue
                record = repository.find_session_record(digest)
                assert (record is not None) == (status == 'VALID')
                print(f'{status} 会话读取检查通过')
            assert repository.find_session_record('migration-verification-missing') is None
            print('现有用户、不存在用户与不存在会话检查通过')
    finally:
        engine.dispose()


if __name__ == '__main__':
    verify()
