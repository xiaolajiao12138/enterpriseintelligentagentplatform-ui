from sqlalchemy import Engine, text


class DatabaseRepository:
    def __init__(self, engine: Engine, schema: str):
        self.engine = engine
        self.schema = schema

    def current_schema(self) -> str | None:
        # 在当前事务设置搜索路径，避免连接归还池后影响其他查询。
        with self.engine.begin() as connection:
            connection.execute(text("SELECT set_config('search_path', :schema, true)"), {'schema': self.schema})
            return connection.execute(text('SELECT current_schema()')).scalar_one()
