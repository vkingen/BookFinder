from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import FastAPI, HTTPException, Query, Response, UploadFile
from fastapi.responses import FileResponse

from . import scans

MAX_BYTES = 30 * 1024 * 1024


@asynccontextmanager
async def lifespan(_):
    scans.start()
    yield


app = FastAPI(lifespan=lifespan)


@app.get("/")
def home():
    return FileResponse(Path(__file__).parent / "index.html")


@app.get("/api/status")
def status():
    return scans.index_state


@app.post("/api/scans")
async def create(photo: UploadFile):
    if scans.index is None:
        raise HTTPException(503, "The book list is not ready yet")
    data = await photo.read(MAX_BYTES + 1)
    if len(data) > MAX_BYTES:
        raise HTTPException(413, "The photo is larger than 30 MB")
    return {"id": scans.add(photo.filename or "photo", data)}


@app.get("/api/scans/{sid}")
def read(sid: int, limit: int = Query(150, ge=0)):
    v = scans.view(sid, limit)
    if v is None:
        raise HTTPException(404, "Scan not found")
    return v


@app.get("/api/scans/{sid}/image")
def image(sid: int):
    s = scans.get(sid)
    if not s or "image" not in s:
        raise HTTPException(404, "Image not ready")
    return Response(s["image"], media_type="image/jpeg")


if __name__ == "__main__":
    import uvicorn
    uvicorn.run(app, host="127.0.0.1", port=8010)
