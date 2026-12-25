from repository.database import DatabaseRepository


class PublicService:
    def __init__(self, database: DatabaseRepository, mode: str):
        self.database = database
        self.mode = mode

    def health(self) -> dict:
        return {
            'status': 'UP',
            'application': 'newplatform',
            'schema': self.database.current_schema(),
            'identityMode': self.mode,
        }

    def auth_mode(self) -> dict:
        return {'mode': self.mode, 'users': []}
