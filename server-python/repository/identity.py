from datetime import datetime

from sqlalchemy import DateTime, func, select, text
from sqlalchemy.orm import DeclarativeBase, Mapped, Session, mapped_column


class Base(DeclarativeBase):
    pass


class User(Base):
    # 映射现有表。数据库结构仍由项目现有 SQL 管理。
    __tablename__ = 'iam_user'
    __table_args__ = {'schema': 'newplatform'}

    id: Mapped[str] = mapped_column(primary_key=True)
    user_name: Mapped[str | None]
    display_name: Mapped[str]
    enabled: Mapped[bool]
    status_cd: Mapped[str]
    profile_source: Mapped[str]
    profile_synced_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))


class LoginSession(Base):
    __tablename__ = 'iam_login_session'
    __table_args__ = {'schema': 'newplatform'}

    id: Mapped[str] = mapped_column(primary_key=True)
    user_id: Mapped[str]
    session_kind: Mapped[str]
    status_cd: Mapped[str]
    expires_at: Mapped[datetime] = mapped_column(DateTime(timezone=True))
    auth_connector_id: Mapped[str | None]
    auth_entry_id: Mapped[str | None]
    external_identity_id: Mapped[str | None]
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=func.now())
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=func.now())


class IdentityRepository:
    def __init__(self, session: Session):
        self.session = session

    def find_user_profile(self, user_id: str) -> User | None:
        # 像 MyBatis 的 findUserProfile 一样读取原始状态，由业务层判断是否可用。
        return self.session.get(User, user_id)

    def find_session_record(self, digest: str) -> LoginSession | None:
        # 这里只读取记录。会话有效期及外部认证来源须由鉴权流程校验。
        return self.session.scalar(select(LoginSession).where(
            LoginSession.id == digest,
            LoginSession.status_cd == 'VALID',
        ))

    def session_source_enabled(self, record: LoginSession) -> bool:
        if record.auth_connector_id is None:
            return True
        return self.session.execute(text('''
            SELECT EXISTS (SELECT 1 FROM newplatform.auth_connector c
                JOIN newplatform.auth_entry e ON e.connector_id=c.id
                JOIN newplatform.auth_external_identity i ON i.connector_id=c.id
                WHERE c.id=:connector AND e.id=:entry AND i.id=:identity
                  AND c.enabled AND e.enabled AND i.enabled
                  AND c.status_cd='VALID' AND e.status_cd='VALID' AND i.status_cd='VALID')
        '''), {'connector': record.auth_connector_id, 'entry': record.auth_entry_id,
               'identity': record.external_identity_id}).scalar_one()

    def user_source_enabled(self, user_id: str) -> bool:
        return self.session.execute(text('''
            SELECT EXISTS (SELECT 1 FROM newplatform.auth_external_identity i
                JOIN newplatform.auth_connector c ON c.id=i.connector_id
                WHERE i.platform_user_id=:user_id AND i.enabled AND c.enabled
                  AND i.status_cd='VALID' AND c.status_cd='VALID')
        '''), {'user_id': user_id}).scalar_one()
