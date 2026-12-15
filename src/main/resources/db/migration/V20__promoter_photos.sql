CREATE TABLE promoter_photos (
  id VARCHAR(36) PRIMARY KEY,
  promoter_id VARCHAR(36) NOT NULL REFERENCES promoters(id),
  upload_id VARCHAR(36) NOT NULL,
  kind VARCHAR(12) NOT NULL CHECK (kind IN ('PROFILE','WORK')),
  source VARCHAR(12) NOT NULL CHECK (source IN ('CAMERA','GALLERY')),
  image_url VARCHAR(160) NOT NULL UNIQUE,
  promoter_name VARCHAR(160) NOT NULL,
  employee_code VARCHAR(80) NOT NULL,
  location_id VARCHAR(80),
  location_name VARCHAR(160),
  timezone VARCHAR(80) NOT NULL,
  captured_at TIMESTAMP WITH TIME ZONE,
  uploaded_at TIMESTAMP WITH TIME ZONE NOT NULL,
  latitude DOUBLE PRECISION CHECK (latitude BETWEEN -90 AND 90),
  longitude DOUBLE PRECISION CHECK (longitude BETWEEN -180 AND 180),
  accuracy_meters DOUBLE PRECISION CHECK (accuracy_meters > 0),
  location_at TIMESTAMP WITH TIME ZONE,
  note VARCHAR(300),
  UNIQUE(promoter_id, upload_id),
  CHECK (kind <> 'WORK' OR (location_id IS NOT NULL AND latitude IS NOT NULL AND longitude IS NOT NULL
    AND accuracy_meters IS NOT NULL AND location_at IS NOT NULL)),
  CHECK ((source = 'CAMERA' AND captured_at IS NOT NULL) OR (source = 'GALLERY' AND captured_at IS NULL))
);

CREATE INDEX promoter_photos_gallery_idx ON promoter_photos(uploaded_at DESC,id DESC);
CREATE INDEX promoter_photos_profile_idx ON promoter_photos(promoter_id,kind,uploaded_at DESC,id DESC);
