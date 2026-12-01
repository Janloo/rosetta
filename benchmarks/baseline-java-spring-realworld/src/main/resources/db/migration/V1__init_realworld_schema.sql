-- Rosetta RealWorld Conduit + File Export Portable Relational Schema (v0.1)
-- Compatible with H2 (MODE=PostgreSQL) and PostgreSQL 15+

CREATE TABLE users (
    id            UUID                     PRIMARY KEY,
    email         VARCHAR(120)             NOT NULL,
    username      VARCHAR(40)              NOT NULL,
    password_hash VARCHAR(255)             NOT NULL,
    bio           VARCHAR(300)             NOT NULL DEFAULT '',
    image         VARCHAR(255),
    created_at    TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at    TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_users_email    UNIQUE (email),
    CONSTRAINT uq_users_username UNIQUE (username)
);

CREATE TABLE follows (
    id          UUID                     PRIMARY KEY,
    follower_id UUID                     NOT NULL,
    followed_id UUID                     NOT NULL,
    created_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_follows_pair     UNIQUE (follower_id, followed_id),
    CONSTRAINT ck_follows_not_self CHECK (follower_id <> followed_id),
    CONSTRAINT fk_follows_follower FOREIGN KEY (follower_id) REFERENCES users (id),
    CONSTRAINT fk_follows_followed FOREIGN KEY (followed_id) REFERENCES users (id)
);

CREATE TABLE articles (
    id              UUID                     PRIMARY KEY,
    slug            VARCHAR(140)             NOT NULL,
    title           VARCHAR(160)             NOT NULL,
    description     VARCHAR(300)             NOT NULL,
    body            VARCHAR(10000)           NOT NULL,
    tag_list        VARCHAR(1024)            NOT NULL DEFAULT '[]',
    author_id       UUID                     NOT NULL,
    author_username VARCHAR(40)              NOT NULL,
    favorites_count INT                      NOT NULL DEFAULT 0,
    version         INT                      NOT NULL DEFAULT 1,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_articles_slug            UNIQUE (slug),
    CONSTRAINT ck_articles_favorites_count CHECK (favorites_count >= 0),
    CONSTRAINT ck_articles_version         CHECK (version >= 1),
    CONSTRAINT fk_articles_author          FOREIGN KEY (author_id) REFERENCES users (id)
);

CREATE TABLE favorites (
    id         UUID                     PRIMARY KEY,
    user_id    UUID                     NOT NULL,
    article_id UUID                     NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_favorites_pair    UNIQUE (user_id, article_id),
    CONSTRAINT fk_favorites_user    FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT fk_favorites_article FOREIGN KEY (article_id) REFERENCES articles (id)
);

CREATE TABLE comments (
    id              UUID                     PRIMARY KEY,
    article_id      UUID                     NOT NULL,
    author_id       UUID                     NOT NULL,
    author_username VARCHAR(40)              NOT NULL,
    body            VARCHAR(2000)            NOT NULL,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_comments_article FOREIGN KEY (article_id) REFERENCES articles (id),
    CONSTRAINT fk_comments_author  FOREIGN KEY (author_id) REFERENCES users (id)
);

CREATE INDEX idx_articles_created ON articles (created_at DESC, id ASC);
CREATE INDEX idx_articles_author_created ON articles (author_id, created_at DESC, id ASC);
CREATE INDEX idx_articles_author_username_created ON articles (author_username, created_at DESC, id ASC);
CREATE INDEX idx_comments_article_created ON comments (article_id, created_at ASC, id ASC);
CREATE INDEX idx_follows_follower ON follows (follower_id, followed_id);
CREATE INDEX idx_favorites_user_article ON favorites (user_id, article_id);
