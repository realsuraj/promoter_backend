CREATE TABLE promoter_coordinate_requests (
  id VARCHAR(36) PRIMARY KEY,
  promoter_id VARCHAR(36) NOT NULL REFERENCES promoters(id) ON DELETE CASCADE,
  location_id VARCHAR(80) NOT NULL,
  latitude DECIMAL(9,6) NOT NULL CHECK (latitude BETWEEN -90 AND 90),
  longitude DECIMAL(9,6) NOT NULL CHECK (longitude BETWEEN -180 AND 180),
  accuracy_meters DOUBLE PRECISION NOT NULL CHECK (accuracy_meters > 0 AND accuracy_meters <= 100),
  captured_at TIMESTAMP WITH TIME ZONE NOT NULL,
  submitted_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
  status VARCHAR(12) NOT NULL CHECK (status IN ('PENDING','APPROVED','REJECTED','CANCELLED')),
  reviewed_at TIMESTAMP WITH TIME ZONE,
  reviewed_by VARCHAR(36)
);

CREATE INDEX promoter_coordinate_requests_latest_idx
  ON promoter_coordinate_requests(promoter_id,location_id,submitted_at DESC,id DESC);
