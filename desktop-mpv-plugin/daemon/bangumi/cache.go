package bangumi

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

type ManualDanmakuEntry struct {
	EpisodeID    int64  `json:"episodeId"`
	AnimeID      int64  `json:"animeId"`
	AnimeTitle   string `json:"animeTitle"`
	EpisodeTitle string `json:"episodeTitle"`
	UpdatedAt    int64  `json:"updatedAt"`
}

type AttributionCacheEntry struct {
	SubjectID   int64  `json:"subjectId"`
	Title       string `json:"title"`
	SubjectType int    `json:"subjectType,omitempty"`
	Manual      bool   `json:"manual"`
	UpdatedAt   int64  `json:"updatedAt"`
}

type FolderConsensusEntry struct {
	SubjectID       int64  `json:"subjectId"`
	Title           string `json:"title"`
	MediaForm       string `json:"mediaForm"`
	DandanAnimeID   int64  `json:"dandanAnimeId"`
	SampleFileTitle string `json:"sampleFileTitle,omitempty"`
	SubjectType     int    `json:"subjectType,omitempty"`
	Manual          bool   `json:"manual"`
	UpdatedAt       int64  `json:"updatedAt"`
}

func BuildScopedFolderCacheKey(sourceScope, normalizedParentDir string) string {
	dir := strings.Trim(strings.ReplaceAll(strings.TrimSpace(normalizedParentDir), "\\", "/"), "/")
	if dir == "" {
		return ""
	}
	scope := strings.ToLower(strings.TrimSpace(sourceScope))
	sum := sha256.Sum256([]byte(scope + "|" + strings.ToLower(dir)))
	return "folder:" + hex.EncodeToString(sum[:])
}

type LocalCache struct {
	mu        sync.Mutex
	dir       string
	manualMap map[string]ManualDanmakuEntry
	attribMap map[string]AttributionCacheEntry
	folderMap map[string]FolderConsensusEntry
}

func NewLocalCache(cacheDir string) *LocalCache {
	c := &LocalCache{
		dir:       cacheDir,
		manualMap: make(map[string]ManualDanmakuEntry),
		attribMap: make(map[string]AttributionCacheEntry),
		folderMap: make(map[string]FolderConsensusEntry),
	}
	if cacheDir != "" {
		_ = os.MkdirAll(cacheDir, 0o755)
		c.load()
	}
	return c
}

func (c *LocalCache) manualPath() string {
	return filepath.Join(c.dir, "manual_matches.json")
}

func (c *LocalCache) attribPath() string {
	return filepath.Join(c.dir, "bangumi_attribution.json")
}

func (c *LocalCache) folderPath() string {
	return filepath.Join(c.dir, "folder_consensus.json")
}

func (c *LocalCache) load() {
	if raw, err := os.ReadFile(c.manualPath()); err == nil {
		_ = json.Unmarshal(raw, &c.manualMap)
	}
	if raw, err := os.ReadFile(c.attribPath()); err == nil {
		_ = json.Unmarshal(raw, &c.attribMap)
	}
	if raw, err := os.ReadFile(c.folderPath()); err == nil {
		_ = json.Unmarshal(raw, &c.folderMap)
	}
}

func (c *LocalCache) saveAtomic(path string, v any) {
	if c.dir == "" {
		return
	}
	data, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
		return
	}
	_ = os.Rename(tmp, path)
}

func (c *LocalCache) LoadManualDanmaku(key string) (ManualDanmakuEntry, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	e, ok := c.manualMap[key]
	return e, ok
}

func (c *LocalCache) SaveManualDanmaku(key string, e ManualDanmakuEntry) {
	if key == "" || e.EpisodeID <= 0 {
		return
	}
	e.UpdatedAt = time.Now().Unix()
	c.mu.Lock()
	c.manualMap[key] = e
	c.saveAtomic(c.manualPath(), c.manualMap)
	c.mu.Unlock()
}

func (c *LocalCache) LoadAttribution(key string) (AttributionCacheEntry, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	e, ok := c.attribMap[key]
	return e, ok
}

// SaveAttribution persists SubjectID, ensuring automatic discovery never overwrites manual override.
func (c *LocalCache) SaveAttribution(key string, subjectID int64, title string, manual bool) {
	c.SaveAttributionWithType(key, subjectID, title, 0, manual)
}

// SaveAttributionWithType persists SubjectID and optional Bangumi SubjectType (2=Anime, 6=Real).
func (c *LocalCache) SaveAttributionWithType(key string, subjectID int64, title string, subjectType int, manual bool) {
	if key == "" || subjectID <= 0 {
		return
	}
	if subjectType < 0 {
		subjectType = 0
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if existing, ok := c.attribMap[key]; ok && existing.Manual && !manual {
		return
	}
	c.attribMap[key] = AttributionCacheEntry{
		SubjectID:   subjectID,
		Title:       title,
		SubjectType: subjectType,
		Manual:      manual,
		UpdatedAt:   time.Now().Unix(),
	}
	c.saveAtomic(c.attribPath(), c.attribMap)
}

func (c *LocalCache) ClearAttribution(key string) {
	if key == "" {
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if _, ok := c.attribMap[key]; ok {
		delete(c.attribMap, key)
		c.saveAtomic(c.attribPath(), c.attribMap)
	}
}

func (c *LocalCache) LoadFolderConsensus(folderKey string) (FolderConsensusEntry, bool) {
	if folderKey == "" {
		return FolderConsensusEntry{}, false
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	e, ok := c.folderMap[folderKey]
	return e, ok
}

func (c *LocalCache) SaveFolderConsensus(folderKey string, entry FolderConsensusEntry) {
	if folderKey == "" || entry.SubjectID <= 0 {
		return
	}
	entry.UpdatedAt = time.Now().Unix()
	c.mu.Lock()
	defer c.mu.Unlock()
	if existing, ok := c.folderMap[folderKey]; ok && existing.Manual && !entry.Manual {
		return
	}
	c.folderMap[folderKey] = entry
	c.saveAtomic(c.folderPath(), c.folderMap)
}

func (c *LocalCache) ClearFolderConsensus(folderKey string) {
	if folderKey == "" {
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if _, ok := c.folderMap[folderKey]; ok {
		delete(c.folderMap, folderKey)
		c.saveAtomic(c.folderPath(), c.folderMap)
	}
}
