
from pathlib import Path

from fastapi import FastAPI
from fastapi.responses import HTMLResponse

from .database import Base, engine
from .routers import auth, devices, device_info

app = FastAPI(
    title="GERMANI AI NEXUS API",
    version="1.0.0",
    description="GERMANI NEXUS Remote AI System"
)


@app.on_event("startup")
def create_tables() -> None:
    Base.metadata.create_all(bind=engine)


@app.get("/")
def home():
    return {
        "message": "GERMANI AI NEXUS API is running",
        "status": "online"
    }


@app.get("/health")
def health():
    return {"status": "ok"}


@app.get("/dashboard", response_class=HTMLResponse)
def dashboard():
    dashboard_file = Path(__file__).with_name("dashboard.html")

    if not dashboard_file.exists():
        return HTMLResponse(
            content="<h1>Dashboard file not found</h1>",
            status_code=404
        )

    return HTMLResponse(
        content=dashboard_file.read_text(encoding="utf-8")
    )


app.include_router(auth.router)
app.include_router(devices.router)
app.include_router(device_info.router)
