FROM python:3.11-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY app.py .
# Charges are stored here; docker-compose mounts a volume so a restart keeps them.
ENV MOCK_DB=/data/charges.db
RUN mkdir -p /data
EXPOSE 8000
CMD ["uvicorn", "--factory", "app:from_env", "--host", "0.0.0.0", "--port", "8000"]
