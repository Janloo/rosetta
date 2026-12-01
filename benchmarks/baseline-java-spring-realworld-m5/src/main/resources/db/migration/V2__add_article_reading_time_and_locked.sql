ALTER TABLE articles ADD COLUMN reading_time_minutes INT NOT NULL DEFAULT 1;
ALTER TABLE articles ADD CONSTRAINT ck_articles_reading_time CHECK (reading_time_minutes >= 1);
ALTER TABLE articles ADD COLUMN locked BOOLEAN NOT NULL DEFAULT FALSE;
