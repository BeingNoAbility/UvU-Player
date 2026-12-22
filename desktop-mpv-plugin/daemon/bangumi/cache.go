package bangumi

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

const (
	maxManualEntries        = 200
	maxFolderDanmakuEntries = 200
	maxAttribEntries        = 300
	maxFolderAttribEntries  = 200
	DefaultAutoCacheTTL     = 14 * 24 * time.Hour
	ShortAutoCacheTTL       = 24 * time.Hour
	epoch2020Unix           = int64(1577836800)
)

type ManualDanmakuEntry struct {
	EpisodeID    int64  `json:"episodeId"`
	AnimeID      int64  `json:"animeId"`
	AnimeTitle   string `json:"animeTitle"`
	EpisodeTitle string `json:"episodeTitle"`
	MatchMethod  string `json:"matchMethod,omitempty"`
	Manual       bool   `json:"manual"`
	UpdatedAt    int64  `json:"updatedAt"`
	ExpiresAt    int64  `json:"expiresAt,omitempty"`
}

func (e ManualDanmakuEntry) isManualBinding() bool {
	if e.Manual {
		return true
	}
	return e.MatchMethod == "" || e.MatchMethod == "MANUAL"
}

type FolderDanmakuBinding struct {
	AnimeID         int64  `json:"animeId"`
	AnimeTitle      string `json:"animeTitle"`
	EpisodeOffset   int    `json:"episodeOffset"`
	MediaForm       string `json:"mediaForm"`
	SampleFileTitle string `json:"sampleFileTitle,omitempty"`
	Manual          bool   `json:"manual"`
	UpdatedAt       int64  `json:"updatedAt"`
	ExpiresAt       int64  `json:"expiresAt,omitempty"`
}

type AttributionCacheEntry struct {
	SubjectID   int64  `json:"subjectId"`
	Title       string `json:"title"`
	SubjectType int    `json:"subjectType,omitempty"`
	Manual      bool   `json:"manual"`
	UpdatedAt   int64  `json:"updatedAt"`
	ExpiresAt   int64  `json:"expiresAt,omitempty"`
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
	ExpiresAt       int64  `json:"expiresAt,omitempty"`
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
	mu               sync.Mutex
	dir              string
	nowFunc          func() time.Time
	manualMap        map[string]ManualDanmakuEntry
	folderDanmakuMap map[string]FolderDanmakuBinding
	attribMap        map[string]AttributionCacheEntry
	folderMap        map[string]FolderConsensusEntry
}

func NewLocalCache(cacheDir string) *LocalCache {
	c := &LocalCache{
		dir:              cacheDir,
		nowFunc:          time.Now,
		manualMap:        make(map[string]ManualDanmakuEntry),
		folderDanmakuMap: make(map[string]FolderDanmakuBinding),
		attribMap:        make(map[string]AttributionCacheEntry),
		folderMap:        make(map[string]FolderConsensusEntry),
	}
	if cacheDir != "" {
		_ = os.MkdirAll(cacheDir, 0o755)
		c.load()
	}
	return c
}

func (c *LocalCache) SetNowFunc(fn func() time.Time) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if fn == nil {
		c.nowFunc = time.Now
	} else {
		c.nowFunc = fn
	}
}

func (c *LocalCache) now() time.Time {
	if c.nowFunc != nil {
		return c.nowFunc()
	}
	return time.Now()
}

func isEntryExpired(manual bool, updatedAtUnix, expiresAtUnix int64, nowUnix int64) bool {
	if manual {
		return false
	}
	if expiresAtUnix > 0 {
		return nowUnix > expiresAtUnix
	}
	return updatedAtUnix > epoch2020Unix && nowUnix-updatedAtUnix > int64(DefaultAutoCacheTTL/time.Second)
}

func (c *LocalCache) manualPath() string {
	return filepath.Join(c.dir, "manual_matches.json")
}

func (c *LocalCache) folderDanmakuPath() string {
	return filepath.Join(c.dir, "folder_danmaku.json")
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
	if raw, err := os.ReadFile(c.folderDanmakuPath()); err == nil {
		_ = json.Unmarshal(raw, &c.folderDanmakuMap)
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
	if err := os.Rename(tmp, path); err != nil {
		// Windows-safe replace fallback when target exists
		_ = os.Remove(path)
		if rerr := os.Rename(tmp, path); rerr != nil {
			_ = os.WriteFile(path, data, 0o600)
			_ = os.Remove(tmp)
		}
	}
}

func trimByTimestamp[T any](m map[string]T, maxEntries int, tsOf func(T) int64) {
	if len(m) <= maxEntries {
		return
	}
	type pair struct {
		k  string
		ts int64
	}
	items := make([]pair, 0, len(m))
	for k, v := range m {
		items = append(items, pair{k: k, ts: tsOf(v)})
	}
	sort.Slice(items, func(i, j int) bool { return items[i].ts > items[j].ts })
	for _, drop := range items[maxEntries:] {
		delete(m, drop.k)
	}
}

func (c *LocalCache) LoadManualDanmaku(key string) (ManualDanmakuEntry, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	e, ok := c.manualMap[key]
	if !ok {
		return ManualDanmakuEntry{}, false
	}
	if isEntryExpired(e.isManualBinding(), e.UpdatedAt, e.ExpiresAt, c.now().Unix()) {
		delete(c.manualMap, key)
		c.saveAtomic(c.manualPath(), c.manualMap)
		return ManualDanmakuEntry{}, false
	}
	return e, true
}

func (c *LocalCache) SaveManualDanmaku(key string, e ManualDanmakuEntry) {
	c.SaveDanmakuWithTTL(key, e, 0)
}

func (c *LocalCache) SaveDanmakuWithTTL(key string, e ManualDanmakuEntry, ttl time.Duration) {
	if key == "" || e.EpisodeID <= 0 {
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	now := c.now()
	isManual := e.isManualBinding()
	e.Manual = isManual
	e.UpdatedAt = now.Unix()
	if isManual {
		e.ExpiresAt = 0
	} else {
		if ttl <= 0 {
			ttl = DefaultAutoCacheTTL
		}
		e.ExpiresAt = now.Add(ttl).Unix()
	}
	if existing, ok := c.manualMap[key]; ok && existing.isManualBinding() && !isManual {
		return
	}
	c.manualMap[key] = e
	trimByTimestamp(c.manualMap, maxManualEntries, func(v ManualDanmakuEntry) int64 { return v.UpdatedAt })
	c.saveAtomic(c.manualPath(), c.manualMap)
}

func (c *LocalCache) LoadFolderDanmaku(folderKey string) (FolderDanmakuBinding, bool) {
	if folderKey == "" {
		return FolderDanmakuBinding{}, false
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	e, ok := c.folderDanmakuMap[folderKey]
	if !ok {
		return FolderDanmakuBinding{}, false
	}
	if isEntryExpired(e.Manual, e.UpdatedAt, e.ExpiresAt, c.now().Unix()) {
		delete(c.folderDanmakuMap, folderKey)
		c.saveAtomic(c.folderDanmakuPath(), c.folderDanmakuMap)
		return FolderDanmakuBinding{}, false
	}
	return e, true
}

func (c *LocalCache) SaveFolderDanmaku(folderKey string, entry FolderDanmakuBinding, ttl time.Duration) {
	if folderKey == "" || entry.AnimeID <= 0 {
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	now := c.now()
	entry.UpdatedAt = now.Unix()
	if entry.Manual {
		entry.ExpiresAt = 0
	} else {
		if ttl <= 0 {
			ttl = DefaultAutoCacheTTL
		}
		entry.ExpiresAt = now.Add(ttl).Unix()
	}
	if existing, ok := c.folderDanmakuMap[folderKey]; ok && existing.Manual && !entry.Manual {
		return
	}
	c.folderDanmakuMap[folderKey] = entry
	trimByTimestamp(c.folderDanmakuMap, maxFolderDanmakuEntries, func(v FolderDanmakuBinding) int64 { return v.UpdatedAt })
	c.saveAtomic(c.folderDanmakuPath(), c.folderDanmakuMap)
}

func (c *LocalCache) LoadAttribution(key string) (AttributionCacheEntry, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	e, ok := c.attribMap[key]
	if !ok {
		return AttributionCacheEntry{}, false
	}
	if isEntryExpired(e.Manual, e.UpdatedAt, e.ExpiresAt, c.now().Unix()) {
		delete(c.attribMap, key)
		c.saveAtomic(c.attribPath(), c.attribMap)
		return AttributionCacheEntry{}, false
	}
	return e, true
}

// SaveAttribution persists SubjectID, ensuring automatic discovery never overwrites manual override.
func (c *LocalCache) SaveAttribution(key string, subjectID int64, title string, manual bool) {
	c.SaveAttributionWithTTL(key, subjectID, title, 0, manual, 0)
}

// SaveAttributionWithType persists SubjectID and optional Bangumi SubjectType (2=Anime, 6=Real).
func (c *LocalCache) SaveAttributionWithType(key string, subjectID int64, title string, subjectType int, manual bool) {
	c.SaveAttributionWithTTL(key, subjectID, title, subjectType, manual, 0)
}

func (c *LocalCache) SaveAttributionWithTTL(key string, subjectID int64, title string, subjectType int, manual bool, ttl time.Duration) {
	if key == "" || subjectID <= 0 {
		return
	}
	if subjectType < 0 {
		subjectType = 0
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	now := c.now()
	var exp int64
	if !manual {
		if ttl <= 0 {
			ttl = DefaultAutoCacheTTL
		}
		exp = now.Add(ttl).Unix()
	}
	if existing, ok := c.attribMap[key]; ok && existing.Manual && !manual {
		return
	}
	c.attribMap[key] = AttributionCacheEntry{
		SubjectID:   subjectID,
		Title:       title,
		SubjectType: subjectType,
		Manual:      manual,
		UpdatedAt:   now.Unix(),
		ExpiresAt:   exp,
	}
	trimByTimestamp(c.attribMap, maxAttribEntries, func(v AttributionCacheEntry) int64 { return v.UpdatedAt })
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

// ClearAttributionIfAuto removes a non-manual attribution entry (preserving manual bindings).
// Returns true if no manual binding remains.
func (c *LocalCache) ClearAttributionIfAuto(key string) bool {
	if key == "" {
		return true
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if existing, ok := c.attribMap[key]; ok {
		if existing.Manual {
			return false
		}
		delete(c.attribMap, key)
		c.saveAtomic(c.attribPath(), c.attribMap)
	}
	return true
}

func (c *LocalCache) LoadFolderConsensus(folderKey string) (FolderConsensusEntry, bool) {
	if folderKey == "" {
		return FolderConsensusEntry{}, false
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	e, ok := c.folderMap[folderKey]
	if !ok {
		return FolderConsensusEntry{}, false
	}
	if isEntryExpired(e.Manual, e.UpdatedAt, e.ExpiresAt, c.now().Unix()) {
		delete(c.folderMap, folderKey)
		c.saveAtomic(c.folderPath(), c.folderMap)
		return FolderConsensusEntry{}, false
	}
	return e, true
}

func (c *LocalCache) SaveFolderConsensus(folderKey string, entry FolderConsensusEntry) {
	c.SaveFolderConsensusWithTTL(folderKey, entry, 0)
}

func (c *LocalCache) SaveFolderConsensusWithTTL(folderKey string, entry FolderConsensusEntry, ttl time.Duration) {
	if folderKey == "" || entry.SubjectID <= 0 {
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	now := c.now()
	entry.UpdatedAt = now.Unix()
	if entry.Manual {
		entry.ExpiresAt = 0
	} else {
		if ttl <= 0 {
			ttl = DefaultAutoCacheTTL
		}
		entry.ExpiresAt = now.Add(ttl).Unix()
	}
	if existing, ok := c.folderMap[folderKey]; ok && existing.Manual && !entry.Manual {
		return
	}
	c.folderMap[folderKey] = entry
	trimByTimestamp(c.folderMap, maxFolderAttribEntries, func(v FolderConsensusEntry) int64 { return v.UpdatedAt })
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

// ClearFolderConsensusIfAuto removes a non-manual folder consensus entry (preserving manual bindings).
// Returns true if no manual folder binding remains.
func (c *LocalCache) ClearFolderConsensusIfAuto(folderKey string) bool {
	if folderKey == "" {
		return true
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if existing, ok := c.folderMap[folderKey]; ok {
		if existing.Manual {
			return false
		}
		delete(c.folderMap, folderKey)
		c.saveAtomic(c.folderPath(), c.folderMap)
	}
	return true
}
