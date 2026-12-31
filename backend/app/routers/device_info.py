
from fastapi import APIRouter, Depends, HTTPException, Query, status
from sqlalchemy import or_
from sqlalchemy.orm import Session

from ..database import get_db
from ..deps import audit, require_admin
from ..models import Device, User
from ..schemas import DeviceOut, DeviceRenameIn
from .devices import _out

router = APIRouter(tags=["device information"])


@router.get(
    "/devices/search",
    response_model=list[DeviceOut],
)
def search_devices(
    q: str = Query(default="", max_length=120),
    user: User = Depends(require_admin),
    db: Session = Depends(get_db),
):
    query = db.query(Device).filter(
        Device.owner_id == user.id,
        Device.revoked == False,
    )

    q = q.strip()

    if q:
        pattern = f"%{q}%"
        query = query.filter(
            or_(
                Device.name.ilike(pattern),
                Device.platform.ilike(pattern),
                Device.model.ilike(pattern),
            )
        )

    results = query.order_by(Device.id.desc()).all()
    return [_out(device) for device in results]


@router.get(
    "/devices/{device_id}",
    response_model=DeviceOut,
)
def get_device_details(
    device_id: int,
    user: User = Depends(require_admin),
    db: Session = Depends(get_db),
):
    device = (
        db.query(Device)
        .filter(
            Device.id == device_id,
            Device.owner_id == user.id,
            Device.revoked == False,
        )
        .first()
    )

    if not device:
        raise HTTPException(
            status_code=status.HTTP_404_NOT_FOUND,
            detail="Device not found",
        )

    return _out(device)


@router.patch(
    "/devices/{device_id}/name",
    response_model=DeviceOut,
)
def rename_device(
    device_id: int,
    body: DeviceRenameIn,
    user: User = Depends(require_admin),
    db: Session = Depends(get_db),
):
    device = (
        db.query(Device)
        .filter(
            Device.id == device_id,
            Device.owner_id == user.id,
            Device.revoked == False,
        )
        .first()
    )

    if not device:
        raise HTTPException(
            status_code=status.HTTP_404_NOT_FOUND,
            detail="Device not found",
        )

    new_name = body.name.strip()

    if not new_name:
        raise HTTPException(
            status_code=status.HTTP_422_UNPROCESSABLE_ENTITY,
            detail="Device name cannot be empty",
        )

    old_name = device.name
    device.name = new_name
    db.commit()
    db.refresh(device)

    audit(
        db,
        "device.renamed",
        user_id=user.id,
        device_id=device.id,
        detail=f"{old_name} -> {new_name}",
    )

    return _out(device)
