FROM python:3.12-slim

WORKDIR /app
ENV TZ=Asia/Shanghai
ENV PYTHONUNBUFFERED=1

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY server.py .
COPY static ./static

EXPOSE 8090

CMD ["python", "server.py"]
