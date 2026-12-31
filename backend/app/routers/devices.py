
from datetime import datetime, timedelta, timezone

from fastapi import APIRouter, Depends, HTTPException, Request, status
from sqlalchemy.orm import Session

from ..config import get_settings
from ..database import get_db
from ..deps import audit, current_device, require_admin
from ..models import (
    AuditLog,
    Device,
    PairingCode,
    RemoteCommand,
    User,
    now,
)
from ..schemas import (
    AuditOut,
    DeviceOut,
    HeartbeatIn,
    PairIn,
    PairOut,
    PairingCodeOut,
    RemoteCommandCreate,
    RemoteCommandOut,
    RemoteCommandResult,
)
from ..security import (
    limiter,
    new_device_token,
    new_pairing_code,
    sha256,
)

router = APIRouter(tags=["devices"])


def _aware(dt):
    if dt is None:
        return None
    return dt if dt.tzinfo else dt.replace(tzinfo=timezone.utc)


def _out(device: Device) -> DeviceOut:
    seen = _aware(device.last_seen)

    online = bool(
        seen
        and (
            datetime.now(timezone.utc) - seen
        ).total_seconds() < get_settings().online_seconds
    )

    return DeviceOut(
        id=device.id,
        name=device.name,
        platform=device.platform,
        model=device.model,
        online=online and not device.revoked,
        battery_percent=device.battery_percent,
        storage_total_mb=device.storage_total_mb,
        storage_free_mb=device.storage_free_mb,
        last_seen=seen,
    )


def _command_out(command: RemoteCommand) -> RemoteCommandOut:
    return RemoteCommandOut(
        id=command.id,
        device_id=command.device_id,
        command=command.command,
        status=command.status,
        created_at=_aware(command.created_at),
        expires_at=_aware(command.expires_at),
    )


@router.post(
    "/pairing/code",
    response_model=PairingCodeOut,
)
def create_pairing_code(
    user: User = Depends(require_admin),
    db: Session = Depends(get_db),
):
    code = new_pairing_code()

    expires = now() + timedelta(
        minutes=get_settings().pairing_minutes
    )

    db.add(
        PairingCode(
            owner_id=user.id,
            code_hash=sha256(code),
            expires_at=expires,
        )
    )

    db.commit()

    audit(
        db,
        "pairing.code_created",
        user_id=user.id,
    )

    return PairingCodeOut(
        code=code,
        expires_at=expires,
    )


@router.post(
    "/pairing/pair",
    response_model=PairOut,
    status_code=201,
)
def pair_device(
    body: PairIn,
    request: Request,
    db: Session = Depends(get_db),
):
    client_ip = (
        request.client.host
        if request.client
        else "unknown"
    )

    if not limiter.allow(
        f"pair:{client_ip}",
        10,
        300,
    ):
        raise HTTPException(
            status.HTTP_429_TOO_MANY_REQUESTS,
            "Too many attempts",
        )

    pairing = (
        db.query(PairingCode)
        .filter(
            PairingCode.code_hash
            == sha256(body.code.strip().upper())
        )
        .first()
    )

    if (
        not pairing
        or pairing.used
        or _aware(pairing.expires_at)
        < datetime.now(timezone.utc)
    ):
        raise HTTPException(
            status.HTTP_400_BAD_REQUEST,
            "Invalid or expired pairing code",
        )

    pairing.used = True

    token = new_device_token()

    device = Device(
        owner_id=pairing.owner_id,
        name=body.name,
        platform=body.platform.lower(),
        model=body.model,
        token_hash=sha256(token),
        last_seen=now(),
    )

    db.add(device)
    db.commit()
    db.refresh(device)

    audit(
        db,
        "device.paired",
        user_id=pairing.owner_id,
        device_id=device.id,
        detail=device.platform,
    )

    return PairOut(
        device_id=device.id,
        device_token=token,
    )


@router.post("/devices/me/heartbeat")
def heartbeat(
    body: HeartbeatIn,
    device: Device = Depends(current_device),
    db: Session = Depends(get_db),
):
    device.battery_percent = body.battery_percent
    device.storage_total_mb = body.storage_total_mb
    device.storage_free_mb = body.storage_free_mb
    device.last_seen = now()

    db.commit()

    return {"ok": True}


@router.get(
    "/devices",
    response_model=list[DeviceOut],
)
def list_devices(
    user: User = Depends(require_admin),
    db: Session = Depends(get_db),
):
    devices = (
        db.query(Device)
        .filter(
            Device.owner_id == user.id,
            Device.revoked == False,
        )
        .all()
    )

    return [_out(device) for device in devices]


@router.delete("/devices/{device_id}")
def revoke_device(
    device_id: int,
    user: User = Depends(require_admin),
    db: Session = Depends(get_db),
):
    device = db.get(Device, device_id)

    if not device or device.owner_id != user.id:
        raise HTTPException(
            status.HTTP_404_NOT_FOUND,
            "Device not found",
        )

    device.revoked = True
    db.commit()

    audit(
        db,
        "device.revoked",
        user_id=user.id,
        device_id=device.id,
    )

    return {"revoked": True}


@router.get(
    "/audit",
    response_model=list[AuditOut],
)
def audit_logs(
    user: User = Depends(require_admin),
    db: Session = Depends(get_db),
):
    rows = (
        db.query(AuditLog)
        .filter(AuditLog.user_id == user.id)
        .order_by(AuditLog.id.desc())
        .limit(200)
        .all()
    )

    return [
        AuditOut(
            id=row.id,
            action=row.action,
            device_id=row.device_id,
            detail=row.detail,
            created_at=row.created_at,
        )
        for row in rows
    ]


# ADMIN: Create a remote command for an owned device.
@router.post(
    "/commands",
    response_model=RemoteCommandOut,
    status_code=201,
)
def create_remote_command(
    body: RemoteCommandCreate,
    user: User = Depends(require_admin),
    db: Session = Depends(get_db),
):
    device = db.get(Device, body.device_id)

    if (
        not device
        or device.owner_id != user.id
        or device.revoked
    ):
        raise HTTPException(
            status.HTTP_404_NOT_FOUND,
            "Device not found",
        )

    command = RemoteCommand(
        owner_id=user.id,
        device_id=device.id,
        command=body.command,
        status="pending",
        expires_at=now() + timedelta(minutes=2),
    )

    db.add(command)
    db.commit()
    db.refresh(command)

    audit(
        db,
        "remote_command.created",
        user_id=user.id,
        device_id=device.id,
        detail=body.command,
    )

    return _command_out(command)


# DEVICE: Fetch pending and previously delivered commands.
# Previously delivered commands are returned again so that
# an Android app restart does not permanently lose approval prompts.
@router.get(
    "/devices/me/commands",
    response_model=list[RemoteCommandOut],
)
def get_device_commands(
    device: Device = Depends(current_device),
    db: Session = Depends(get_db),
):
    current_time = datetime.now(timezone.utc)

    commands = (
        db.query(RemoteCommand)
        .filter(
            RemoteCommand.device_id == device.id,
            RemoteCommand.status.in_(["pending", "delivered"]),
        )
        .order_by(RemoteCommand.id.asc())
        .all()
    )

    available = []

    for command in commands:
        if _aware(command.expires_at) <= current_time:
            command.status = "failed"
            command.completed_at = now()
            continue

        # Keep delivered commands available until the device
        # reports completed or failed, or the command expires.
        command.status = "delivered"
        available.append(command)

    db.commit()

    return [_command_out(command) for command in available]


# DEVICE: Report command execution result.
@router.post(
    "/devices/me/commands/{command_id}/result",
)
def report_command_result(
    command_id: int,
    body: RemoteCommandResult,
    device: Device = Depends(current_device),
    db: Session = Depends(get_db),
):
    command = (
        db.query(RemoteCommand)
        .filter(
            RemoteCommand.id == command_id,
            RemoteCommand.device_id == device.id,
        )
        .first()
    )

    if not command:
        raise HTTPException(
            status.HTTP_404_NOT_FOUND,
            "Command not found",
        )

    if command.status not in ("pending", "delivered"):
        raise HTTPException(
            status.HTTP_409_CONFLICT,
            "Command already processed or expired",
        )

    if _aware(command.expires_at) <= datetime.now(timezone.utc):
        command.status = "failed"
        command.completed_at = now()
        db.commit()

        raise HTTPException(
            status.HTTP_410_GONE,
            "Command expired",
        )

    command.status = body.status
    command.completed_at = now()

    db.commit()

    audit(
        db,
        f"remote_command.{body.status}",
        user_id=device.owner_id,
        device_id=device.id,
        detail=f"{command.command}: {body.detail or 'No details'}",
    )

    return {
        "ok": True,
        "command_id": command.id,
        "status": command.status,
    }
