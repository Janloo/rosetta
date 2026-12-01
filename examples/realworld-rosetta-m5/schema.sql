-- Rosetta RealWorld Conduit + File Export Portable Relational Schema (v0.2 - M5 post RW-MNT-1..3)
-- Compatible with H2 (MODE=PostgreSQL) and PostgreSQL 15+

CREATE TABLE users (
    id            VARCHAR(36)  NOT NULL,
    email         VARCHAR(120) NOT NULL,
    username      VARCHAR(40)  NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    bio           VARCHAR(300) NOT NULL DEFAULT '',
    image         VARCHAR(255),
    created_at    TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at    TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_users          PRIMARY KEY (id),
    CONSTRAINT uq_users_email    UNIQUE (email),
    CONSTRAINT uq_users_username UNIQUE (username)
);

CREATE TABLE follows (
    id          VARCHAR(36) NOT NULL,
    follower_id VARCHAR(36) NOT NULL,
    followed_id VARCHAR(36) NOT NULL,
    created_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_follows      PRIMARY KEY (id),
    CONSTRAINT uq_follows_pair UNIQUE (follower_id, followed_id)
);

CREATE TABLE articles (
    id                   VARCHAR(36)    NOT NULL,
    slug                 VARCHAR(140)   NOT NULL,
    title                VARCHAR(160)   NOT NULL,
    description          VARCHAR(300)   NOT NULL,
    body                 VARCHAR(10000) NOT NULL,
    tag_list             VARCHAR(1024)  NOT NULL DEFAULT '[]',
    author_id            VARCHAR(36)    NOT NULL,
    author_username      VARCHAR(40)    NOT NULL,
    favorites_count      INTEGER        NOT NULL DEFAULT 0,
    version              INTEGER        NOT NULL DEFAULT 1,
    created_at           TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at           TIMESTAMP WITH TIME ZONE NOT NULL,
    reading_time_minutes INTEGER        NOT NULL DEFAULT 1,
    locked               BOOLEAN        NOT NULL DEFAULT FALSE,
    CONSTRAINT pk_articles              PRIMARY KEY (id),
    CONSTRAINT uq_articles_slug         UNIQUE (slug),
    CONSTRAINT ck_articles_favs         CHECK (favorites_count >= 0),
    CONSTRAINT ck_articles_ver          CHECK (version >= 1),
    CONSTRAINT ck_articles_reading_time CHECK (reading_time_minutes >= 1)
);

CREATE TABLE favorites (
    id         VARCHAR(36) NOT NULL,
    user_id    VARCHAR(36) NOT NULL,
    article_id VARCHAR(36) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_favorites      PRIMARY KEY (id),
    CONSTRAINT uq_favorites_pair UNIQUE (user_id, article_id)
);

CREATE TABLE comments (
    id              VARCHAR(36)   NOT NULL,
    article_id      VARCHAR(36)   NOT NULL,
    author_id       VARCHAR(36)   NOT NULL,
    author_username VARCHAR(40)   NOT NULL,
    body            VARCHAR(2000) NOT NULL,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_comments PRIMARY KEY (id)
);

CREATE INDEX idx_articles_created ON articles (created_at DESC, id ASC);
CREATE INDEX idx_articles_author  ON articles (author_username, created_at DESC, id ASC);
CREATE INDEX idx_comments_article ON comments (article_id, created_at ASC, id ASC);
