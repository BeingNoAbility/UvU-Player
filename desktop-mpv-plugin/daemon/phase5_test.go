package main_test

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/app"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/bangumi"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/config"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/extract"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/ipc"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/security"
)

func TestPhase5GatewayConfigAndProxyValidation(t *testing.T) {
	if u := security.DandanplayProxyURL(); !strings.HasPrefix(u, "https://") || !strings.HasSuffix(u, "/dandan") {
		t.Fatalf("unexpected dandan proxy url: %q", u)
	}
	if u := security.BangumiGatewayAPIBaseURL(); !strings.HasPrefix(u, "https://") || !strings.HasSuffix(u, "/bgm") {
		t.Fatalf("unexpected bgm gateway api url: %q", u)
	}
	if u := security.BangumiGatewayImageBaseURL(); !strings.HasPrefix(u, "https://") || !strings.HasSuffix(u, "/bgm/i") {
		t.Fatalf("unexpected bgm gateway image url: %q", u)
	}
	if k := security.GatewayAPIKey(); len(k) < 32 {
		t.Fatalf("unexpected gateway api key len: %d", len(k))
	}

	if norm, ok := config.ValidateNetworkProxyURL("  HTTP://127.0.0.1:7890/ "); !ok || norm != "http://127.0.0.1:7890" {
		t.Fatalf("expected valid http proxy, got norm=%q ok=%v", norm, ok)
	}
	if norm, ok := config.ValidateNetworkProxyURL("socks5://127.0.0.1:1080"); !ok || norm != "socks5://127.0.0.1:1080" {
		t.Fatalf("expected valid socks5 proxy, got norm=%q ok=%v", norm, ok)
	}
	if norm, ok := config.ValidateNetworkProxyURL("   "); !ok || norm != "" {
		t.Fatalf("expected empty proxy valid, got norm=%q ok=%v", norm, ok)
	}
	for _, bad := range []string{
		"http://user:pass@127.0.0.1:7890",
		"https://127.0.0.1:7890",
		"http://127.0.0.1:0",
		"http://127.0.0.1:70000",
		"http://127.0.0.1:7890/path",
	} {
		if _, ok := config.ValidateNetworkProxyURL(bad); ok {
			t.Fatalf("expected proxy %q to be rejected", bad)
		}
	}
}

func TestPhase5DesensitizeLogicalPathAndBangumiURLBridge(t *testing.T) {
	got := app.DesensitizeLogicalPath("https://user:secret@nas.example.test:8443/openlist/dav/EVA/1.%E6%97%A7TV+%E5%89%A7%E5%9C%BA%E7%89%88/01.mkv?sign=xyz")
	if got != "openlist/dav/EVA/1.旧TV+剧场版/01.mkv" {
		t.Fatalf("unexpected logical path: %q", got)
	}

	if id := bangumi.ExtractBangumiSubjectIDFromURL("https://bangumi.tv/subject/400602"); id == nil || *id != 400602 {
		t.Fatalf("expected 400602, got %v", id)
	}
	if id := bangumi.ExtractBangumiSubjectIDFromURL("https://bgm.tv/subject/328609/"); id == nil || *id != 328609 {
		t.Fatalf("expected 328609, got %v", id)
	}
	if id := bangumi.ExtractBangumiSubjectIDFromURL("https://example.test/subject/999"); id != nil {
		t.Fatalf("expected nil for non-bangumi host, got %v", *id)
	}
}

type fakeExtCatalog struct {
	supportsRelated bool
	relatedCalls    int
}

func (f *fakeExtCatalog) SupportsRelatedSubjects() bool { return f.supportsRelated }
func (f *fakeExtCatalog) Search(ctx context.Context, keyword string, limit int) ([]bangumi.Candidate, error) {
	return f.SearchWithTypes(ctx, keyword, limit, []int{2})
}
func (f *fakeExtCatalog) SearchWithTypes(ctx context.Context, keyword string, limit int, types []int) ([]bangumi.Candidate, error) {
	t2 := 2
	ep22 := 22
	plat := "TV"
	return []bangumi.Candidate{
		{SubjectID: 100, Title: "3月的狮子", Type: &t2, EpisodeCount: &ep22, Platform: &plat},
	}, nil
}
func (f *fakeExtCatalog) GetSubject(ctx context.Context, id int64) (*bangumi.Candidate, error) {
	t2 := 2
	plat := "TV"
	switch id {
	case 100:
		return &bangumi.Candidate{SubjectID: 100, Title: "3月的狮子", Type: &t2, Platform: &plat}, nil
	case 200:
		return &bangumi.Candidate{SubjectID: 200, Title: "3月的狮子 第二季", Type: &t2, Platform: &plat}, nil
	case 400602:
		return &bangumi.Candidate{SubjectID: 400602, Title: "葬送的芙莉莲", Type: &t2, Platform: &plat}, nil
	}
	return nil, nil
}
func (f *fakeExtCatalog) GetRelatedSubjects(ctx context.Context, id int64) ([]bangumi.RelatedSubject, error) {
	f.relatedCalls++
	if id == 100 {
		return []bangumi.RelatedSubject{{ID: 200, Type: 2, NameCN: "3月的狮子 第二季", Relation: "续集"}}, nil
	}
	return nil, nil
}

type fakeEpComments struct{}

func (fakeEpComments) ResolveEpisodes(ctx context.Context, subjectID int64) ([]bangumi.EpisodeRef, error) {
	var eps []bangumi.EpisodeRef
	baseSort := 0
	baseID := int64(1000)
	if subjectID == 200 {
		baseSort = 22
		baseID = 2000
	}
	for i := 1; i <= 22; i++ {
		epF := float64(i)
		eps = append(eps, bangumi.EpisodeRef{
			ID:        baseID + int64(i),
			SubjectID: subjectID,
			Type:      0,
			Ep:        &epF,
			Sort:      float64(baseSort + i),
		})
	}
	return eps, nil
}
func (fakeEpComments) GetEpisodeComments(context.Context, int64) ([]bangumi.EpisodeCommentThread, error) {
	return nil, nil
}
func (fakeEpComments) GetSubjectReviews(context.Context, int64, int, int) ([]bangumi.SubjectReviewSummary, int, error) {
	return nil, 0, nil
}
func (fakeEpComments) GetReviewDetail(context.Context, int64) (*bangumi.ReviewDetail, error) {
	return nil, nil
}

func TestPhase5SequelGraphOfficialAndGatewaySkip(t *testing.T) {
	sig := extract.ParseMediaIdentitySignals("24.mkv", "动画/3月的狮子/24.mkv", []string{"01.mkv", "24.mkv"})

	// OFFICIAL mode walks sequel graph for overflowing ep 24 -> subject 200, ep 2002
	offCat := &fakeExtCatalog{supportsRelated: true}
	offRes := bangumi.NewStandaloneResolver(offCat, fakeEpComments{}, nil).Resolve(context.Background(), bangumi.AttributionRequest{
		FileName: "24.mkv",
		Signals:  &sig,
	})
	if offRes.SubjectID == nil || *offRes.SubjectID != 200 || offRes.EpisodeID == nil || *offRes.EpisodeID != 2002 {
		t.Fatalf("expected sequel walk to subject=200 ep=2002, got %+v", offRes)
	}
	if offCat.relatedCalls == 0 {
		t.Fatalf("expected GetRelatedSubjects call in OFFICIAL mode")
	}

	// GATEWAY mode skips GetRelatedSubjects gracefully
	gwCat := &fakeExtCatalog{supportsRelated: false}
	gwRes := bangumi.NewStandaloneResolver(gwCat, fakeEpComments{}, nil).Resolve(context.Background(), bangumi.AttributionRequest{
		FileName: "24.mkv",
		Signals:  &sig,
	})
	if gwRes.SubjectID == nil || *gwRes.SubjectID != 100 || gwCat.relatedCalls != 0 {
		t.Fatalf("expected gateway graceful skip (subject=100, relatedCalls=0), got res=%+v calls=%d", gwRes, gwCat.relatedCalls)
	}
}

func TestGatewayUserAgentAndSeason1NoiseFiltering(t *testing.T) {
	if ua := security.GatewayUserAgent(); !strings.HasPrefix(ua, "UnU-Player/") {
		t.Fatalf("expected whitelisted gateway User-Agent, got %q", ua)
	}

	sig := extract.ParseMediaIdentitySignals("S01E01.mkv", "电视剧/半泽直树/第一季/S01E01.mkv", []string{"S01E01.mkv", "S01E02.mkv"})
	if sig.SeriesRoot != "半泽直树" {
		t.Fatalf("expected seriesRoot 半泽直树, got %q", sig.SeriesRoot)
	}
	for _, q := range sig.QueryCandidates {
		if strings.EqualFold(q, "S01E01") {
			t.Fatalf("bare S01E01 must not leak into QueryCandidates: %v", sig.QueryCandidates)
		}
	}

	t6 := 6
	s1 := 1
	ep1 := 1
	pJp := "日剧"
	pUs := "美剧"
	r1, r2, r3 := 3458, 1854, 120
	dis := bangumi.DisambiguateCandidatesWithOptions([]bangumi.Candidate{
		{SubjectID: 73955, Title: "半泽直树", Type: &t6, Platform: &pJp, RatingTotal: &r1},
		{SubjectID: 108596, Title: "半泽直树2", Type: &t6, Platform: &pJp, RatingTotal: &r2},
		{SubjectID: 3898, Title: "好汉两个半 第一季", Type: &t6, Platform: &pUs, RatingTotal: &r3},
	}, "半泽直树", &s1, &ep1, &sig, []int{6})
	if dis.Chosen == nil || dis.Chosen.SubjectID != 73955 || dis.Conflict {
		t.Fatalf("expected 73955 半泽直树 without conflict, got %+v", dis)
	}
}

type fakeFolderAndBridgeCatalog struct {
	searchCalls  int
	searchResult []bangumi.Candidate
	subjects     map[int64]bangumi.Candidate
}

func (f *fakeFolderAndBridgeCatalog) SupportsRelatedSubjects() bool { return true }
func (f *fakeFolderAndBridgeCatalog) Search(ctx context.Context, kw string, limit int) ([]bangumi.Candidate, error) {
	return f.SearchWithTypes(ctx, kw, limit, []int{2})
}
func (f *fakeFolderAndBridgeCatalog) SearchWithTypes(ctx context.Context, kw string, limit int, types []int) ([]bangumi.Candidate, error) {
	f.searchCalls++
	var out []bangumi.Candidate
	for _, c := range f.searchResult {
		if c.Type == nil {
			out = append(out, c)
			continue
		}
		for _, t := range types {
			if *c.Type == t {
				out = append(out, c)
				break
			}
		}
	}
	return out, nil
}
func (f *fakeFolderAndBridgeCatalog) GetSubject(ctx context.Context, id int64) (*bangumi.Candidate, error) {
	if c, ok := f.subjects[id]; ok {
		copy := c
		return &copy, nil
	}
	return nil, nil
}
func (f *fakeFolderAndBridgeCatalog) GetRelatedSubjects(ctx context.Context, id int64) ([]bangumi.RelatedSubject, error) {
	return nil, nil
}

func TestFolderConsensusRomajiHitAndBridgeTypeGuardAndDisplayFileName(t *testing.T) {
	// 1) ExtractDisplayFileName decodes HTTP URLs, strips query, preserves '+'
	rawURL := "https://user:pass@nas.local:8443/openlist/dav/%E5%8A%A8%E7%94%BB/1.%E6%97%A7TV+%E5%89%A7%E5%9C%BA%E7%89%88/%5BDBD-Raws%5D%5B%E9%93%83%E8%8A%BD%E4%B9%8B%E6%97%85%5D.mkv?sign=secret"
	logical := app.DesensitizeLogicalPath(rawURL)
	if got := app.ExtractDisplayFileName(rawURL, logical); got != "[DBD-Raws][铃芽之旅].mkv" {
		t.Fatalf("ExtractDisplayFileName mismatch: got=%q", got)
	}

	// 2) FolderConsensusCache hits Romaji fansub Ep 35 in Chinese folder while rejecting conflicting Chinese title
	t2, r8k := 2, 8000
	pTV := "TV"
	ep11 := 11
	cat := &fakeFolderAndBridgeCatalog{
		searchResult: []bangumi.Candidate{
			{SubjectID: 328195, Title: "鬼灭之刃 游郭篇", Type: &t2, EpisodeCount: &ep11, Platform: &pTV, RatingTotal: &r8k},
		},
	}
	cache := bangumi.NewLocalCache("")
	resolver := bangumi.NewStandaloneResolver(cat, nil, cache)

	siblings := []string{
		"[BeanSub&FZSD&LoliHouse] Kimetsu no Yaiba - 34 [WebRip 1080p].mkv",
		"[BeanSub&FZSD&LoliHouse] Kimetsu no Yaiba - 35 [WebRip 1080p].mkv",
		"[BeanSub&FZSD&LoliHouse] Kimetsu no Yaiba - 36 [WebRip 1080p].mkv",
	}
	sig34 := extract.ParseMediaIdentitySignals(siblings[0], "动画/鬼灭之刃/4.第三季 游郭篇/"+siblings[0], siblings)
	folderKey := bangumi.BuildScopedFolderCacheKey("DESKTOP", sig34.NormalizedParentDir)
	res34 := resolver.Resolve(context.Background(), bangumi.AttributionRequest{
		CacheKey:       "ep34",
		FileName:       sig34.FileName,
		Signals:        &sig34,
		FolderCacheKey: folderKey,
	})
	if res34.SubjectID == nil || *res34.SubjectID != 328195 {
		t.Fatalf("expected 328195 for ep34, got %+v", res34)
	}

	cat.searchCalls = 0
	sig35 := extract.ParseMediaIdentitySignals(siblings[1], "动画/鬼灭之刃/4.第三季 游郭篇/"+siblings[1], siblings)
	res35 := resolver.Resolve(context.Background(), bangumi.AttributionRequest{
		CacheKey:       "ep35",
		FileName:       sig35.FileName,
		Signals:        &sig35,
		FolderCacheKey: folderKey,
	})
	if res35.SubjectID == nil || *res35.SubjectID != 328195 || cat.searchCalls != 0 {
		t.Fatalf("expected folder cache hit (0 searches) for Romaji ep35, got res=%+v calls=%d", res35, cat.searchCalls)
	}

	alienSig := extract.ParseMediaIdentitySignals("完全无关的中文番剧 - 01.mkv", "动画/鬼灭之刃/4.第三季 游郭篇/完全无关的中文番剧 - 01.mkv", siblings)
	resolver.Resolve(context.Background(), bangumi.AttributionRequest{
		CacheKey:       "alien",
		FileName:       alienSig.FileName,
		Signals:        &alienSig,
		FolderCacheKey: folderKey,
	})
	if cat.searchCalls == 0 {
		t.Fatalf("expected same-script conflicting Chinese title to bypass folder cache")
	}

	// 3) Tier 5 bangumiUrl bridge rejects type=2 anime for REAL drama directory and falls through to type=6 华语剧 decisively
	t6, r1223, r3, r2, ep30 := 6, 1223, 3, 2, 30
	pDrama, pOther, pMovie := "华语剧", "其他", "电影"
	date2023 := "2023-01-15"
	bridgeCat := &fakeFolderAndBridgeCatalog{
		subjects: map[int64]bangumi.Candidate{
			309311: {SubjectID: 309311, Title: "三体", Type: &t2},
		},
		searchResult: []bangumi.Candidate{
			{SubjectID: 136633, Title: "三体", Type: &t6, Platform: &pOther, RatingTotal: &r3},
			{SubjectID: 499428, Title: "三体", Type: &t6, Platform: &pMovie, RatingTotal: &r2},
			{SubjectID: 388982, Title: "三体", Date: &date2023, Type: &t6, EpisodeCount: &ep30, Platform: &pDrama, RatingTotal: &r1223},
		},
	}
	dramaSig := extract.ParseMediaIdentitySignals("Three.Body.S01E01.2023.2160p.DV.mp4", "电视剧/三体 (2023)/Three.Body.S01E01.2023.2160p.DV.mp4", []string{"Three.Body.S01E01.2023.2160p.DV.mp4", "Three.Body.S01E02.2023.2160p.DV.mp4"})
	bridgeRes := bangumi.NewStandaloneResolver(bridgeCat, nil, bangumi.NewLocalCache("")).Resolve(context.Background(), bangumi.AttributionRequest{
		CacheKey:         "three-body",
		FileName:         dramaSig.FileName,
		DandanAnimeTitle: "三体",
		DandanBangumiURL: "https://bangumi.tv/subject/309311",
		Signals:          &dramaSig,
	})
	if bridgeRes.SubjectID == nil || *bridgeRes.SubjectID != 388982 || bridgeRes.Conflict {
		t.Fatalf("expected REAL drama to reject type=2 bridge and resolve type=6 华语剧 388982 without conflict, got %+v", bridgeRes)
	}
}

type sloppyAndCountingCatalog struct {
	getSubjectCalls int
	subjects        map[int64]bangumi.Candidate
	unfiltered      []bangumi.Candidate
}

func (c *sloppyAndCountingCatalog) SupportsRelatedSubjects() bool { return false }
func (c *sloppyAndCountingCatalog) Search(ctx context.Context, kw string, limit int) ([]bangumi.Candidate, error) {
	return c.unfiltered, nil
}
func (c *sloppyAndCountingCatalog) SearchWithTypes(ctx context.Context, kw string, limit int, types []int) ([]bangumi.Candidate, error) {
	// Intentionally returns unfiltered candidates (e.g. type=2 anime even when types=[6]) to verify resolver guard
	return c.unfiltered, nil
}
func (c *sloppyAndCountingCatalog) GetSubject(ctx context.Context, id int64) (*bangumi.Candidate, error) {
	c.getSubjectCalls++
	if s, ok := c.subjects[id]; ok {
		cp := s
		return &cp, nil
	}
	return nil, nil
}
func (c *sloppyAndCountingCatalog) GetRelatedSubjects(ctx context.Context, id int64) ([]bangumi.RelatedSubject, error) {
	return nil, nil
}

func TestLegacyAutoCacheSelfHealingAndStrictRealBridgeAndSearchTypeFilter(t *testing.T) {
	t2, t6 := 2, 6
	pWeb, pDrama := "WEB", "华语剧"
	sig := extract.ParseMediaIdentitySignals(
		"[三体].Three.Body.2023.S01E01.2160p.WEB-DL.HEVC.mp4",
		"openlist/dav/电视剧/三体/[三体].Three.Body.2023.S01E01.2160p.WEB-DL.HEVC.mp4",
		[]string{
			"[三体].Three.Body.2023.S01E01.2160p.WEB-DL.HEVC.mp4",
			"[三体].Three.Body.2023.S01E02.2160p.WEB-DL.HEVC.mp4",
		},
	)
	folderKey := bangumi.BuildScopedFolderCacheKey("DESKTOP", sig.NormalizedParentDir)

	cat := &sloppyAndCountingCatalog{
		subjects: map[int64]bangumi.Candidate{
			309311: {SubjectID: 309311, Title: "三体", Type: &t2, Platform: &pWeb},
			388982: {SubjectID: 388982, Title: "三体", Type: &t6, Platform: &pDrama},
		},
		// Sloppy catalog leaks type=2 anime into search results when types=[6]
		unfiltered: []bangumi.Candidate{
			{SubjectID: 309311, Title: "三体", Type: &t2, Platform: &pWeb},
		},
	}

	// 1) Legacy untyped auto-cache (episode + folder) pointing to type=2 309311 self-heals & evicts, and sloppy search type=2 is filtered out
	cache := bangumi.NewLocalCache("")
	cache.SaveAttribution("tb-ep1", 309311, "三体", false)
	cache.SaveFolderConsensus(folderKey, bangumi.FolderConsensusEntry{
		SubjectID:       309311,
		Title:           "三体",
		MediaForm:       string(extract.FormTV),
		SampleFileTitle: "三体",
		Manual:          false,
	})
	resolver := bangumi.NewStandaloneResolver(cat, nil, cache)
	res := resolver.Resolve(context.Background(), bangumi.AttributionRequest{
		CacheKey:       "tb-ep1",
		FileName:       sig.FileName,
		Signals:        &sig,
		FolderCacheKey: folderKey,
	})
	if res.SubjectID != nil {
		t.Fatalf("expected poisoned legacy type=2 auto-cache & sloppy type=2 search to be rejected, got %+v", res)
	}
	if _, ok := cache.LoadAttribution("tb-ep1"); ok {
		t.Fatal("expected poisoned episode auto-cache entry to be evicted")
	}
	if _, ok := cache.LoadFolderConsensus(folderKey); ok {
		t.Fatal("expected poisoned folder consensus entry to be evicted")
	}

	// 2) Valid legacy untyped type=6 auto-cache backfills SubjectType=6 once, then hits with 0 GetSubject calls
	cat.getSubjectCalls = 0
	cache.SaveAttribution("tb-valid", 388982, "三体", false)
	valid1 := resolver.Resolve(context.Background(), bangumi.AttributionRequest{
		CacheKey: "tb-valid",
		FileName: sig.FileName,
		Signals:  &sig,
	})
	if valid1.SubjectID == nil || *valid1.SubjectID != 388982 || cat.getSubjectCalls != 1 {
		t.Fatalf("expected 388982 with 1 verification call, got res=%+v calls=%d", valid1, cat.getSubjectCalls)
	}
	if loaded, ok := cache.LoadAttribution("tb-valid"); !ok || loaded.SubjectType != 6 {
		t.Fatalf("expected backfilled SubjectType=6, got %+v ok=%v", loaded, ok)
	}
	cat.getSubjectCalls = 0
	valid2 := resolver.Resolve(context.Background(), bangumi.AttributionRequest{
		CacheKey: "tb-valid",
		FileName: sig.FileName,
		Signals:  &sig,
	})
	if valid2.SubjectID == nil || *valid2.SubjectID != 388982 || cat.getSubjectCalls != 0 {
		t.Fatalf("expected 0 GetSubject calls on backfilled cache, got res=%+v calls=%d", valid2, cat.getSubjectCalls)
	}

	// 3) Manual override (even type=2) is strictly preserved
	cat.getSubjectCalls = 0
	cache.SaveAttribution("tb-manual", 309311, "三体", true)
	manualRes := resolver.Resolve(context.Background(), bangumi.AttributionRequest{
		CacheKey: "tb-manual",
		FileName: sig.FileName,
		Signals:  &sig,
	})
	if manualRes.SubjectID == nil || *manualRes.SubjectID != 309311 || cat.getSubjectCalls != 0 {
		t.Fatalf("expected manual override 309311 preserved with 0 calls, got res=%+v calls=%d", manualRes, cat.getSubjectCalls)
	}

	// 4) Strict REAL directory rejects unverified bangumiUrl bridge when GetSubject returns nil
	nilBridgeRes := resolver.Resolve(context.Background(), bangumi.AttributionRequest{
		CacheKey:         "tb-nil-bridge",
		FileName:         sig.FileName,
		DandanAnimeTitle: "三体",
		DandanBangumiURL: "https://bangumi.tv/subject/999999",
		Signals:          &sig,
	})
	if nilBridgeRes.SubjectID != nil {
		t.Fatalf("expected strict REAL directory to reject unverified nil-subject bridge, got %+v", nilBridgeRes)
	}
}

func TestReloadCommentsHUDPreservesRealCategorySignals(t *testing.T) {
	td := t.TempDir()
	dramaDir := filepath.Join(td, "电视剧", "三体 (2023)")
	if err := os.MkdirAll(dramaDir, 0o755); err != nil {
		t.Fatal(err)
	}
	videoPath := filepath.Join(dramaDir, "[三体].Three.Body.2023.S01E01.2160p.WEB-DL.mp4")
	if err := os.WriteFile(videoPath, []byte("three-body-real-ep1"), 0o644); err != nil {
		t.Fatal(err)
	}

	var mu sync.Mutex
	var seenSearchTypes [][]int
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.URL.Path == "/api/v2/match":
			_, _ = w.Write([]byte(`{"isMatched":true,"matches":[{"episodeId":101,"animeId":501,"animeTitle":"三体","episodeTitle":"第1话"}]}`))
		case r.URL.Path == "/api/v2/comment/101":
			_, _ = w.Write([]byte(`{"count":1,"comments":[{"cid":1,"p":"1.0,1,16777215","m":"test"}]}`))
		case r.URL.Path == "/api/v2/bangumi/501":
			_, _ = w.Write([]byte(`{"bangumi":{"animeId":501,"animeTitle":"三体","bangumiUrl":"https://bangumi.tv/subject/309311","episodes":[{"episodeId":101,"episodeNumber":"1","episodeTitle":"第1话"}]}}`))
		case r.URL.Path == "/v0/subjects/309311":
			_, _ = w.Write([]byte(`{"id":309311,"type":2,"name":"三体","name_cn":"三体","platform":"WEB"}`))
		case r.URL.Path == "/v0/search/subjects":
			var body struct {
				Filter struct {
					Type []int `json:"type"`
				} `json:"filter"`
			}
			_ = json.NewDecoder(r.Body).Decode(&body)
			mu.Lock()
			seenSearchTypes = append(seenSearchTypes, body.Filter.Type)
			mu.Unlock()
			// Simulate type=6 returning empty (like GATEWAY), while type=2 would wrongly return 309311!
			for _, tp := range body.Filter.Type {
				if tp == 2 {
					_, _ = w.Write([]byte(`{"data":[{"id":309311,"type":2,"name":"三体","name_cn":"三体","platform":"WEB","rating":{"total":5000}}]}`))
					return
				}
			}
			_, _ = w.Write([]byte(`{"data":[]}`))
		default:
			_, _ = w.Write([]byte(`{}`))
		}
	}))
	defer srv.Close()

	sockPath := filepath.Join(td, "mpv.sock")
	mpvMock := newMockMpvServer(t, sockPath, videoPath)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	client, err := ipc.Connect(ctx, sockPath)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()

	cfg := config.DefaultConfig()
	cfg.DebugState = true
	cfg.CacheDir = filepath.Join(td, "cache")
	cfg.DandanplayUseProxy = false
	cfg.DandanplayBaseURL = srv.URL
	cfg.DanmakuAllowInsecureHTTP = true
	cfg.BangumiSourcePreset = "OFFICIAL"
	cfg.BangumiOfficialBaseURL = srv.URL
	cfg.BangumiNextBaseURL = srv.URL
	cfg.BangumiCommentsEnabled = true

	eng := app.NewEngine(cfg, client)
	go func() { _ = eng.Run(ctx) }()

	// Wait for initial pipeline to load danmaku and finish initial REAL attribution (must stay SubjectID=0)
	_ = waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.Path == videoPath && s.DanmakuCount == 1
	})
	time.Sleep(150 * time.Millisecond)

	// Press 'C' (toggle_comments), which calls reloadCommentsAttribution when SubjectID==nil
	mpvMock.emitPropChange("user-data/uvu-cmd", `{"seq":1,"cmd":"toggle_comments"}`)
	_ = waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.HUDMode == "comments"
	})
	time.Sleep(250 * time.Millisecond)

	// Verify reloadCommentsAttribution preserved REAL CategoryHint (only searched type=[6], never type=2!)
	mu.Lock()
	recorded := append([][]int(nil), seenSearchTypes...)
	mu.Unlock()
	if len(recorded) < 2 {
		t.Fatalf("expected at least 2 Bangumi search calls (initial + toggle_comments reload), got %v", recorded)
	}
	for i, types := range recorded {
		if len(types) != 1 || types[0] != 6 {
			t.Fatalf("search #%d dropped REAL CategoryHint: want types=[6], got %v", i, types)
		}
	}
	mpvMock.mu.Lock()
	rawDebug, _ := mpvMock.props["user-data/uvu-osd-debug"].(string)
	mpvMock.mu.Unlock()
	var finalSnap app.DebugSnapshot
	if rawDebug != "" {
		if err := json.Unmarshal([]byte(rawDebug), &finalSnap); err == nil {
			if finalSnap.BangumiSubjectID != 0 {
				t.Fatalf("pressing C on REAL drama must NOT misattribute to type=2 anime 309311, got subjectId=%d", finalSnap.BangumiSubjectID)
			}
		}
	}
}

func TestGatewayCircuitBreaker429FastFailAndNoApiKeyLeakToOfficial(t *testing.T) {
	now := time.Unix(1700000000, 0)
	bangumi.ResetSharedGatewayGateForTest(func() time.Time { return now })
	defer bangumi.ResetSharedGatewayGateForTest(nil)

	gate := bangumi.SharedGatewayGate()
	// 429 fast-fail: AwaitSlot must return ErrRateLimited immediately without blocking 10s
	gate.RecordRateLimit("10")
	start := time.Now()
	err := gate.AwaitSlot(context.Background())
	if err == nil || time.Since(start) > 500*time.Millisecond {
		t.Fatalf("expected immediate 429 fast-fail, err=%v elapsed=%v", err, time.Since(start))
	}
	if gate.IsGatewayCircuitOpen() {
		t.Fatal("10s 429 should not open 5-min circuit breaker")
	}

	// Severe 429 (>=15s) opens circuit for 5 min
	gate.RecordRateLimit("20")
	if !gate.IsGatewayCircuitOpen() {
		t.Fatal("expected severe 429 (>=15s) to open gateway circuit")
	}

	// Verify GATEWAY fallback sends ZERO X-API-Key to OFFICIAL server
	var gotOfficialApiKey string
	var officialHits int
	officialSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		officialHits++
		gotOfficialApiKey = r.Header.Get("X-API-Key")
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"id":400602,"type":2,"name":"Frieren","name_cn":"葬送的芙莉莲"}`))
	}))
	defer officialSrv.Close()

	gwSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Error(w, "gateway down", http.StatusBadGateway)
	}))
	defer gwSrv.Close()

	cfg := config.DefaultConfig()
	cfg.BangumiSourcePreset = "GATEWAY"
	cfg.DanmakuAllowInsecureHTTP = true
	cat := bangumi.NewHTTPCatalog(cfg)
	cat.SetGatewayBaseURLForTest(gwSrv.URL, "secret-gw-key")
	cat.SetOfficialFallbackURLForTest(officialSrv.URL)

	cand, gerr := cat.GetSubject(context.Background(), 400602)
	if gerr != nil || cand == nil || cand.SubjectID != 400602 {
		t.Fatalf("expected fallback to OFFICIAL when gateway circuit open, cand=%+v err=%v", cand, gerr)
	}
	if officialHits != 1 || gotOfficialApiKey != "" {
		t.Fatalf("OFFICIAL fallback must receive zero X-API-Key (hits=%d key=%q)", officialHits, gotOfficialApiKey)
	}
}

func TestCommentMemoryCacheDetachedLeaderSurvivesFirstCallerCancel(t *testing.T) {
	cache := bangumi.NewCommentMemoryCache[int64, string](5*time.Minute, 16)
	started := make(chan struct{})
	release := make(chan struct{})
	var loadCount int
	var mu sync.Mutex

	loader := func(ctx context.Context) (string, error) {
		mu.Lock()
		loadCount++
		mu.Unlock()
		close(started)
		select {
		case <-release:
			return "loaded-ok", nil
		case <-ctx.Done():
			return "", ctx.Err()
		}
	}

	ctx1, cancel1 := context.WithCancel(context.Background())
	err1Ch := make(chan error, 1)
	go func() {
		_, err := cache.GetOrLoad(ctx1, 42, loader)
		err1Ch <- err
	}()

	<-started
	res2Ch := make(chan string, 1)
	err2Ch := make(chan error, 1)
	go func() {
		v, err := cache.GetOrLoad(context.Background(), 42, loader)
		res2Ch <- v
		err2Ch <- err
	}()
	time.Sleep(20 * time.Millisecond)

	// Cancel caller 1 while caller 2 is waiting on the same key
	cancel1()
	if err := <-err1Ch; err == nil {
		t.Fatal("expected caller 1 to receive cancellation error")
	}

	close(release)
	if err := <-err2Ch; err != nil {
		t.Fatalf("caller 2 failed after caller 1 cancelled: %v", err)
	}
	if got := <-res2Ch; got != "loaded-ok" {
		t.Fatalf("expected loaded-ok, got %q", got)
	}
	mu.Lock()
	defer mu.Unlock()
	if loadCount != 1 {
		t.Fatalf("expected singleflight loadCount=1, got %d", loadCount)
	}
}

func TestLocalCacheAutoTTLAndManualPreservation(t *testing.T) {
	now := time.Unix(1700000000, 0)
	c := bangumi.NewLocalCache(t.TempDir())
	c.SetNowFunc(func() time.Time { return now })

	c.SaveAttributionWithTTL("auto", 101, "自动番", 2, false, bangumi.ShortAutoCacheTTL)
	c.SaveAttribution("manual", 202, "手动番", true)
	c.SaveFolderDanmaku("folder:1", bangumi.FolderDanmakuBinding{
		AnimeID:       50,
		AnimeTitle:    "某番",
		EpisodeOffset: 1,
		Manual:        true,
	}, 0)

	if _, ok := c.LoadAttribution("auto"); !ok {
		t.Fatal("expected auto entry hit before TTL")
	}
	now = now.Add(bangumi.ShortAutoCacheTTL + time.Minute)
	if _, ok := c.LoadAttribution("auto"); ok {
		t.Fatal("expected auto entry to expire after 24h TTL")
	}
	if _, ok := c.LoadAttribution("manual"); !ok {
		t.Fatal("expected manual attribution to never expire")
	}
	if fb, ok := c.LoadFolderDanmaku("folder:1"); !ok || fb.EpisodeOffset != 1 {
		t.Fatalf("expected manual folder danmaku binding preserved, got %+v ok=%v", fb, ok)
	}
}
