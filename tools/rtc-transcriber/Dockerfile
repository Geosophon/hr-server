# Supply an approved immutable Python 3.12 image reference at build time.
ARG PYTHON_IMAGE
FROM ${PYTHON_IMAGE}
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1 TZ=UTC
WORKDIR /app
COPY requirements.lock ./
RUN pip install --no-cache-dir -r requirements.lock
COPY core.py worker.py ./
USER 10001:10001
CMD ["python", "worker.py"]
