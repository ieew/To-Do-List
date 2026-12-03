from typing import Annotated, Literal

from pydantic import Field

from app.features.auth.schemas import _StrictModel
from app.features.sync_push.schemas import OpIn

Seq = Annotated[int, Field(strict=True, ge=0, le=2**63 - 1)]
Limit = Annotated[int, Field(strict=True, ge=1, le=500)]
RestrictedToken = Annotated[str, Field(min_length=1, max_length=128)]


class Credentials(_StrictModel):
    username: str = Field(min_length=1, max_length=128)
    password: str = Field(min_length=1, max_length=128)
    expected_user_id: str = Field(min_length=1, max_length=64)
    device_id: str = Field(min_length=1, max_length=64)
    request_id: str = Field(min_length=1, max_length=128, pattern=r"^[A-Za-z0-9_-]+$")


class MergeRequest(Credentials):
    base_seq: Seq | None
    ops: list[OpIn]


class Choice(_StrictModel):
    id: str = Field(min_length=1, max_length=64)
    version: str = Field(min_length=1, max_length=64)
    choice: Literal["local", "cloud"]


class ResolveRequest(_StrictModel):
    resolution_token: RestrictedToken
    choices: list[Choice] = Field(max_length=10000)


class CloudStart(Credentials):
    limit: Limit = 200


class CloudPage(_StrictModel):
    snapshot_token: RestrictedToken
    after_seq: Seq
    limit: Limit = 200


class CloudActivate(_StrictModel):
    snapshot_token: RestrictedToken
