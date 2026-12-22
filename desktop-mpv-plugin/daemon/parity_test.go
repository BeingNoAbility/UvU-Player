package main_test

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/bangumi"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/dandan"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/danmaku"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/extract"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/match"
)

func loadFixture(t *testing.T, name string) []byte {
	t.Helper()
	candidates := []string{
		filepath.Join("..", "..", "spec", "fixtures", name),
		filepath.Join("..", "spec", "fixtures", name),
	}
	for _, path := range candidates {
		if raw, err := os.ReadFile(path); err == nil {
			return raw
		}
	}
	if os.Getenv("UVU_ALLOW_MISSING_SPEC") == "1" {
		t.Skipf("skipping parity test for %s: spec/fixtures absent with UVU_ALLOW_MISSING_SPEC=1", name)
	}
	t.Fatalf("failed to load fixture %s (checked %v)", name, candidates)
	return nil
}

func assertIntPtrEq(t *testing.T, label string, want, got *int) {
	t.Helper()
	if want == nil && got == nil {
		return
	}
	if want == nil || got == nil || *want != *got {
		t.Fatalf("%s mismatch: want=%v got=%v", label, intPtrVal(want), intPtrVal(got))
	}
}

func assertInt64PtrEq(t *testing.T, label string, want, got *int64) {
	t.Helper()
	if want == nil && got == nil {
		return
	}
	if want == nil || got == nil || *want != *got {
		t.Fatalf("%s mismatch: want=%v got=%v", label, int64PtrVal(want), int64PtrVal(got))
	}
}

func assertStrPtrEq(t *testing.T, label string, want, got *string) {
	t.Helper()
	if want == nil && got == nil {
		return
	}
	if want == nil || got == nil || *want != *got {
		t.Fatalf("%s mismatch: want=%v got=%v", label, strPtrVal(want), strPtrVal(got))
	}
}

func intPtrVal(p *int) any {
	if p == nil {
		return nil
	}
	return *p
}

func int64PtrVal(p *int64) any {
	if p == nil {
		return nil
	}
	return *p
}

func strPtrVal(p *string) any {
	if p == nil {
		return nil
	}
	return *p
}

func assertFloat64PtrEq(t *testing.T, label string, want, got *float64) {
	t.Helper()
	if want == nil && got == nil {
		return
	}
	if want == nil || got == nil || *want != *got {
		t.Fatalf("%s mismatch: want=%v got=%v", label, want, got)
	}
}

func TestParityEpisodeExtract(t *testing.T) {
	var fx struct {
		Cases []struct {
			Name           string   `json:"name"`
			Input          string   `json:"input"`
			Episode        *int     `json:"episode"`
			Season         *int     `json:"season"`
			SxxExx         *string  `json:"sxxExx"`
			CleanKeyword   string   `json:"cleanKeyword"`
			IsSpecial      *bool    `json:"isSpecial"`
			SpecialIndex   *int     `json:"specialIndex"`
			EpisodeDecimal *float64 `json:"episodeDecimal"`
		} `json:"cases"`
	}
	if err := json.Unmarshal(loadFixture(t, "episode_extract.json"), &fx); err != nil {
		t.Fatal(err)
	}
	for _, c := range fx.Cases {
		assertIntPtrEq(t, c.Name+" episode", c.Episode, extract.ExtractEpisode(c.Input))
		assertIntPtrEq(t, c.Name+" season", c.Season, extract.ExtractSeason(c.Input))
		assertStrPtrEq(t, c.Name+" sxxExx", c.SxxExx, extract.FormatSxxExx(c.Input))
		if got := extract.CleanSearchKeyword(c.Input); got != c.CleanKeyword {
			t.Fatalf("%s cleanKeyword mismatch: want=%q got=%q", c.Name, c.CleanKeyword, got)
		}
		if c.IsSpecial != nil {
			sp := extract.ExtractSpecialInfo(c.Input)
			if (sp != nil) != *c.IsSpecial {
				t.Fatalf("%s isSpecial mismatch: want=%v got=%v", c.Name, *c.IsSpecial, sp != nil)
			}
			var gotIdx *int
			if sp != nil {
				v := sp.Index
				gotIdx = &v
			}
			assertIntPtrEq(t, c.Name+" specialIndex", c.SpecialIndex, gotIdx)
			assertFloat64PtrEq(t, c.Name+" episodeDecimal", c.EpisodeDecimal, extract.ExtractFractionalEpisode(c.Input))
		}
	}
}

func TestParityMediaIdentitySignals(t *testing.T) {
	var fx struct {
		Cases []struct {
			Name             string   `json:"name"`
			FileName         string   `json:"fileName"`
			LogicalPath      string   `json:"logicalPath"`
			SiblingFileNames []string `json:"siblingFileNames"`
			Expected         struct {
				CategoryHint          string  `json:"categoryHint"`
				MediaFormHint         string  `json:"mediaFormHint"`
				SeriesRoot            string  `json:"seriesRoot"`
				ArcSubtitle           *string `json:"arcSubtitle"`
				SeasonHint            *int    `json:"seasonHint"`
				IsFinalSeason         bool    `json:"isFinalSeason"`
				EpisodeHint           *int    `json:"episodeHint"`
				RegularSiblingCount   int     `json:"regularSiblingCount"`
				SiblingMinEpisode     *int    `json:"siblingMinEpisode"`
				SiblingMaxEpisode     *int    `json:"siblingMaxEpisode"`
				IsHeterogeneousFolder bool    `json:"isHeterogeneousFolder"`
				IsGenericFolder       bool    `json:"isGenericFolder"`
				FirstQuery            string   `json:"firstQuery"`
				QueryContains         *string  `json:"queryContains"`
				PartHint              *int     `json:"partHint"`
				IsSpecial             *bool    `json:"isSpecial"`
				SpecialIndex          *int     `json:"specialIndex"`
				EpisodeDecimalHint    *float64 `json:"episodeDecimalHint"`
			} `json:"expected"`
		} `json:"cases"`
	}
	if err := json.Unmarshal(loadFixture(t, "media_identity_signals.json"), &fx); err != nil {
		t.Fatal(err)
	}
	for _, c := range fx.Cases {
		sig := extract.ParseMediaIdentitySignals(c.FileName, c.LogicalPath, c.SiblingFileNames)
		if string(sig.CategoryHint) != c.Expected.CategoryHint {
			t.Fatalf("%s categoryHint: want=%s got=%s", c.Name, c.Expected.CategoryHint, sig.CategoryHint)
		}
		if string(sig.MediaFormHint) != c.Expected.MediaFormHint {
			t.Fatalf("%s mediaFormHint: want=%s got=%s", c.Name, c.Expected.MediaFormHint, sig.MediaFormHint)
		}
		if sig.SeriesRoot != c.Expected.SeriesRoot {
			t.Fatalf("%s seriesRoot: want=%q got=%q", c.Name, c.Expected.SeriesRoot, sig.SeriesRoot)
		}
		assertStrPtrEq(t, c.Name+" arcSubtitle", c.Expected.ArcSubtitle, sig.ArcSubtitle)
		assertIntPtrEq(t, c.Name+" seasonHint", c.Expected.SeasonHint, sig.SeasonHint)
		if sig.IsFinalSeason != c.Expected.IsFinalSeason {
			t.Fatalf("%s isFinalSeason: want=%v got=%v", c.Name, c.Expected.IsFinalSeason, sig.IsFinalSeason)
		}
		assertIntPtrEq(t, c.Name+" episodeHint", c.Expected.EpisodeHint, sig.EpisodeHint)
		if sig.RegularSiblingCount != c.Expected.RegularSiblingCount {
			t.Fatalf("%s regularSiblingCount: want=%d got=%d", c.Name, c.Expected.RegularSiblingCount, sig.RegularSiblingCount)
		}
		assertIntPtrEq(t, c.Name+" siblingMinEpisode", c.Expected.SiblingMinEpisode, sig.SiblingMinEpisode)
		assertIntPtrEq(t, c.Name+" siblingMaxEpisode", c.Expected.SiblingMaxEpisode, sig.SiblingMaxEpisode)
		if sig.IsHeterogeneousFolder != c.Expected.IsHeterogeneousFolder {
			t.Fatalf("%s isHeterogeneousFolder: want=%v got=%v", c.Name, c.Expected.IsHeterogeneousFolder, sig.IsHeterogeneousFolder)
		}
		if sig.IsGenericFolder != c.Expected.IsGenericFolder {
			t.Fatalf("%s isGenericFolder: want=%v got=%v", c.Name, c.Expected.IsGenericFolder, sig.IsGenericFolder)
		}
		firstQ := ""
		if len(sig.QueryCandidates) > 0 {
			firstQ = sig.QueryCandidates[0]
		}
		if firstQ != c.Expected.FirstQuery {
			t.Fatalf("%s firstQuery: want=%q got=%q (all=%v)", c.Name, c.Expected.FirstQuery, firstQ, sig.QueryCandidates)
		}
		if c.Expected.QueryContains != nil {
			found := false
			for _, q := range sig.QueryCandidates {
				if q == *c.Expected.QueryContains {
					found = true
					break
				}
			}
			if !found {
				t.Fatalf("%s queryContains=%q missing in %v", c.Name, *c.Expected.QueryContains, sig.QueryCandidates)
			}
		}
		if c.Expected.PartHint != nil {
			assertIntPtrEq(t, c.Name+" partHint", c.Expected.PartHint, sig.PartHint)
		}
		if c.Expected.IsSpecial != nil {
			if sig.IsSpecial != *c.Expected.IsSpecial {
				t.Fatalf("%s isSpecial: want=%v got=%v", c.Name, *c.Expected.IsSpecial, sig.IsSpecial)
			}
			assertIntPtrEq(t, c.Name+" specialIndex", c.Expected.SpecialIndex, sig.SpecialIndex)
			assertFloat64PtrEq(t, c.Name+" episodeDecimalHint", c.Expected.EpisodeDecimalHint, sig.EpisodeDecimalHint)
		}
	}
}

func TestParityDandanplaySignatureAndHash(t *testing.T) {
	var fx struct {
		PrefixMD5MaxBytes int64 `json:"prefixMd5MaxBytes"`
		SignatureCases    []struct {
			Name              string `json:"name"`
			AppID             string `json:"appId"`
			Timestamp         int64  `json:"timestamp"`
			Path              string `json:"path"`
			AppSecret         string `json:"appSecret"`
			ExpectedSignature string `json:"expectedSignature"`
		} `json:"signatureCases"`
		HashVectors []struct {
			Name              string `json:"name"`
			UTF8Text          string `json:"utf8Text"`
			ExpectedMD5Hex    string `json:"expectedMd5Hex"`
			ExpectedSHA256Hex string `json:"expectedSha256Hex"`
		} `json:"hashVectors"`
	}
	if err := json.Unmarshal(loadFixture(t, "dandanplay_signature.json"), &fx); err != nil {
		t.Fatal(err)
	}
	if fx.PrefixMD5MaxBytes != dandan.PrefixMD5MaxBytes {
		t.Fatalf("PrefixMD5MaxBytes want %d got %d", fx.PrefixMD5MaxBytes, dandan.PrefixMD5MaxBytes)
	}
	for _, c := range fx.SignatureCases {
		got := dandan.Signature(c.AppID, c.Timestamp, c.Path, c.AppSecret)
		if got != c.ExpectedSignature {
			t.Fatalf("%s signature: want=%s got=%s", c.Name, c.ExpectedSignature, got)
		}
	}
	for _, v := range fx.HashVectors {
		if got := dandan.MD5Hex([]byte(v.UTF8Text)); got != v.ExpectedMD5Hex {
			t.Fatalf("%s md5: want=%s got=%s", v.Name, v.ExpectedMD5Hex, got)
		}
		if got := dandan.SHA256Hex(v.UTF8Text); got != v.ExpectedSHA256Hex {
			t.Fatalf("%s sha256: want=%s got=%s", v.Name, v.ExpectedSHA256Hex, got)
		}
	}
}

func TestParityDanmakuMatchRules(t *testing.T) {
	var fx struct {
		ExplicitSeasonCases []struct {
			Title          string `json:"title"`
			ExpectedSeason *int   `json:"expectedSeason"`
		} `json:"explicitSeasonCases"`
		SelectAnimeForSeasonCases []struct {
			Name   string `json:"name"`
			Season *int   `json:"season"`
			Animes []struct {
				AnimeID    int64  `json:"animeId"`
				AnimeTitle string `json:"animeTitle"`
			} `json:"animes"`
			ExpectedAnimeID *int64 `json:"expectedAnimeId"`
		} `json:"selectAnimeForSeasonCases"`
		LocateEpisodeCases []struct {
			Name     string `json:"name"`
			Episodes []struct {
				EpisodeID     int64   `json:"episodeId"`
				EpisodeNumber *string `json:"episodeNumber"`
				EpisodeTitle  string  `json:"episodeTitle"`
			} `json:"episodes"`
			FileName              string `json:"fileName"`
			EpisodeHint           *int   `json:"episodeHint"`
			EpisodeOrdinalHint    *int   `json:"episodeOrdinalHint"`
			BangumiEpisodeOffset  int64  `json:"bangumiEpisodeOffset"`
			AllowReverseOffset    bool   `json:"allowReverseOffset"`
			AllowFileNameFallback bool     `json:"allowFileNameFallback"`
			SiblingMinEpisode     *int     `json:"siblingMinEpisode"`
			IsSpecial             bool     `json:"isSpecial"`
			SpecialIndex          *int     `json:"specialIndex"`
			EpisodeDecimalHint    *float64 `json:"episodeDecimalHint"`
			ExpectedEpisodeID     *int64   `json:"expectedEpisodeId"`
		} `json:"locateEpisodeCases"`
		SelectAnimeForFileNameSearchCases []struct {
			Name       string `json:"name"`
			FileName   string `json:"fileName"`
			SeasonHint *int   `json:"seasonHint"`
			Animes     []struct {
				AnimeID    int64  `json:"animeId"`
				AnimeTitle string `json:"animeTitle"`
			} `json:"animes"`
			ExpectedAnimeID *int64 `json:"expectedAnimeId"`
		} `json:"selectAnimeForFileNameSearchCases"`
	}
	if err := json.Unmarshal(loadFixture(t, "danmaku_match_rules.json"), &fx); err != nil {
		t.Fatal(err)
	}
	for _, c := range fx.ExplicitSeasonCases {
		assertIntPtrEq(t, "explicitSeason:"+c.Title, c.ExpectedSeason, match.ExtractExplicitSeason(c.Title))
	}
	for _, c := range fx.SelectAnimeForSeasonCases {
		var list []match.Anime
		for _, a := range c.Animes {
			list = append(list, match.Anime{AnimeID: a.AnimeID, AnimeTitle: a.AnimeTitle})
		}
		var gotID *int64
		if sel := match.SelectAnimeForSeason(list, c.Season); sel != nil {
			v := sel.AnimeID
			gotID = &v
		}
		assertInt64PtrEq(t, c.Name, c.ExpectedAnimeID, gotID)
	}
	for _, c := range fx.LocateEpisodeCases {
		var eps []match.Episode
		for _, ep := range c.Episodes {
			eps = append(eps, match.Episode{EpisodeID: ep.EpisodeID, EpisodeNumber: ep.EpisodeNumber, EpisodeTitle: ep.EpisodeTitle})
		}
		var gotID *int64
		if found := match.LocateEpisodeWithHints(eps, c.FileName, c.EpisodeHint, c.EpisodeOrdinalHint, c.BangumiEpisodeOffset, c.AllowReverseOffset, c.AllowFileNameFallback, c.SiblingMinEpisode, c.IsSpecial, c.SpecialIndex, c.EpisodeDecimalHint); found != nil {
			v := found.EpisodeID
			gotID = &v
		}
		assertInt64PtrEq(t, c.Name, c.ExpectedEpisodeID, gotID)
	}
	for _, c := range fx.SelectAnimeForFileNameSearchCases {
		var list []match.Anime
		for _, a := range c.Animes {
			list = append(list, match.Anime{AnimeID: a.AnimeID, AnimeTitle: a.AnimeTitle})
		}
		season := c.SeasonHint
		if season == nil {
			season = extract.ExtractSeason(c.FileName)
		}
		var gotID *int64
		if sel := match.SelectAnimeForFileNameSearch(list, season); sel != nil {
			v := sel.AnimeID
			gotID = &v
		}
		assertInt64PtrEq(t, c.Name, c.ExpectedAnimeID, gotID)
	}
}

func TestParityBangumiAttribution(t *testing.T) {
	var fx struct {
		StandaloneAttributionCases []struct {
			Name                 string   `json:"name"`
			FileName             string   `json:"fileName"`
			LogicalPath          string   `json:"logicalPath"`
			SiblingFileNames     []string `json:"siblingFileNames"`
			DandanAnimeTitle     *string  `json:"dandanAnimeTitle"`
			EpisodeHint          *int     `json:"episodeHint"`
			AllowedTypes         []int    `json:"allowedTypes"`
			BangumiSearchResults []struct {
				SubjectID    int64   `json:"subjectId"`
				Title        string  `json:"title"`
				Type         *int    `json:"type"`
				Date         *string `json:"date"`
				EpisodeCount *int    `json:"episodeCount"`
				Platform     *string `json:"platform"`
				RatingTotal  *int    `json:"ratingTotal"`
			} `json:"bangumiSearchResults"`
			ExpectedSubjectID *int64 `json:"expectedSubjectId"`
			ExpectedConflict  bool   `json:"expectedConflict"`
		} `json:"standaloneAttributionCases"`
		ResolveEpisodeCases []struct {
			Name                        string   `json:"name"`
			EpisodeHint                 *int     `json:"episodeHint"`
			AllowCumulativeSortFallback bool     `json:"allowCumulativeSortFallback"`
			SiblingMinEpisode           *int     `json:"siblingMinEpisode"`
			AllowZero                   bool     `json:"allowZero"`
			IsSpecial                   bool     `json:"isSpecial"`
			SpecialIndex                *int     `json:"specialIndex"`
			EpisodeDecimalHint          *float64 `json:"episodeDecimalHint"`
			Episodes                    []struct {
				ID     int64    `json:"id"`
				Type   int      `json:"type"`
				Ep     *float64 `json:"ep"`
				Sort   float64  `json:"sort"`
				Name   string   `json:"name"`
				NameCN string   `json:"nameCn"`
			} `json:"episodes"`
			ExpectedEpisodeID *int64 `json:"expectedEpisodeId"`
			ExpectedConflict  bool   `json:"expectedConflict"`
		} `json:"resolveEpisodeCases"`
	}
	if err := json.Unmarshal(loadFixture(t, "bangumi_attribution.json"), &fx); err != nil {
		t.Fatal(err)
	}
	for _, c := range fx.StandaloneAttributionCases {
		var sig *extract.MediaIdentitySignals
		if c.LogicalPath != "" || len(c.SiblingFileNames) > 0 {
			parsed := extract.ParseMediaIdentitySignals(c.FileName, c.LogicalPath, c.SiblingFileNames)
			sig = &parsed
		}
		allowedTypes := c.AllowedTypes
		if len(allowedTypes) == 0 {
			if sig != nil {
				allowedTypes = sig.CategoryHint.PrimaryBangumiTypes()
			} else {
				allowedTypes = []int{2}
			}
		}
		query := extract.CleanSearchKeyword(c.FileName)
		season := extract.ExtractSeason(c.FileName)
		if sig != nil {
			if len(sig.QueryCandidates) > 0 {
				query = sig.QueryCandidates[0]
			}
			if sig.SeasonHint != nil {
				season = sig.SeasonHint
			}
		}
		if c.DandanAnimeTitle != nil {
			query = *c.DandanAnimeTitle
			season = match.ExtractExplicitSeason(query)
		}
		var cands []bangumi.Candidate
		for _, r := range c.BangumiSearchResults {
			cands = append(cands, bangumi.Candidate{
				SubjectID:    r.SubjectID,
				Title:        r.Title,
				Date:         r.Date,
				Type:         r.Type,
				EpisodeCount: r.EpisodeCount,
				Platform:     r.Platform,
				RatingTotal:  r.RatingTotal,
			})
		}
		dis := bangumi.DisambiguateCandidatesWithOptions(cands, query, season, c.EpisodeHint, sig, allowedTypes)
		var gotID *int64
		if dis.Chosen != nil {
			v := dis.Chosen.SubjectID
			gotID = &v
		}
		assertInt64PtrEq(t, c.Name+" subjectId", c.ExpectedSubjectID, gotID)
		if dis.Conflict != c.ExpectedConflict {
			t.Fatalf("%s conflict: want=%v got=%v", c.Name, c.ExpectedConflict, dis.Conflict)
		}
	}
	for _, c := range fx.ResolveEpisodeCases {
		eps := make([]bangumi.EpisodeRef, len(c.Episodes))
		for i, ep := range c.Episodes {
			eps[i] = bangumi.EpisodeRef{
				ID:     ep.ID,
				Type:   ep.Type,
				Ep:     ep.Ep,
				Sort:   ep.Sort,
				Name:   ep.Name,
				NameCN: ep.NameCN,
			}
		}
		gotID, _, _, gotConflict := bangumi.ResolveEpisodeFromListFull(eps, c.EpisodeHint, c.AllowCumulativeSortFallback, c.SiblingMinEpisode, c.AllowZero, c.IsSpecial, c.SpecialIndex, c.EpisodeDecimalHint)
		assertInt64PtrEq(t, c.Name+" episodeId", c.ExpectedEpisodeID, gotID)
		if gotConflict != c.ExpectedConflict {
			t.Fatalf("%s conflict: want=%v got=%v", c.Name, c.ExpectedConflict, gotConflict)
		}
	}
}

func TestParityBiliXML(t *testing.T) {
	var fx struct {
		Cases []struct {
			Name     string `json:"name"`
			XML      string `json:"xml"`
			Expected []struct {
				TimeSec float64 `json:"timeSec"`
				Mode    int     `json:"mode"`
				Color   int     `json:"color"`
				Text    string  `json:"text"`
			} `json:"expected"`
		} `json:"cases"`
	}
	if err := json.Unmarshal(loadFixture(t, "bili_xml.json"), &fx); err != nil {
		t.Fatal(err)
	}
	for _, c := range fx.Cases {
		got := dandan.ParseBiliXML(c.XML)
		if len(got) != len(c.Expected) {
			t.Fatalf("%s len mismatch: want=%d got=%d (%+v)", c.Name, len(c.Expected), len(got), got)
		}
		for i, exp := range c.Expected {
			if got[i].TimeSec != exp.TimeSec || int(got[i].Mode) != exp.Mode || got[i].Color != exp.Color || got[i].Text != exp.Text {
				t.Fatalf("%s[%d] mismatch: want=%+v got=%+v", c.Name, i, exp, got[i])
			}
		}
	}
}

func TestParityBBCodeParse(t *testing.T) {
	var fx struct {
		ParseCases []struct {
			Name                  string    `json:"name"`
			Input                 string    `json:"input"`
			ImageBaseURL          string    `json:"imageBaseUrl"`
			ExpectedHasSpoiler    bool      `json:"expectedHasSpoiler"`
			ExpectedEmojis        []string  `json:"expectedEmojis"`
			ExpectedLinks         []string  `json:"expectedLinks"`
			ExpectedImageURLs     []*string `json:"expectedImageUrls"`
			ExpectedPlainContains []string  `json:"expectedPlainContains"`
		} `json:"parseCases"`
	}
	if err := json.Unmarshal(loadFixture(t, "bbcode_parse.json"), &fx); err != nil {
		t.Fatal(err)
	}
	for _, c := range fx.ParseCases {
		parsed := bangumi.ParseBBCode(c.Input, c.ImageBaseURL)
		if parsed.HasSpoiler != c.ExpectedHasSpoiler {
			t.Fatalf("%s hasSpoiler: want=%v got=%v", c.Name, c.ExpectedHasSpoiler, parsed.HasSpoiler)
		}
		var emojis, links []string
		var imgs []*string
		for _, n := range parsed.Nodes {
			switch n.Kind {
			case bangumi.NodeEmoji:
				emojis = append(emojis, n.Emoji)
			case bangumi.NodeLink:
				links = append(links, n.URL)
			case bangumi.NodeImage:
				if n.HasURL {
					u := n.URL
					imgs = append(imgs, &u)
				} else {
					imgs = append(imgs, nil)
				}
			}
		}
		if c.ExpectedEmojis != nil && strings.Join(emojis, ",") != strings.Join(c.ExpectedEmojis, ",") {
			t.Fatalf("%s emojis: want=%v got=%v", c.Name, c.ExpectedEmojis, emojis)
		}
		if c.ExpectedLinks != nil && strings.Join(links, ",") != strings.Join(c.ExpectedLinks, ",") {
			t.Fatalf("%s links: want=%v got=%v", c.Name, c.ExpectedLinks, links)
		}
		if c.ExpectedImageURLs != nil {
			if len(imgs) != len(c.ExpectedImageURLs) {
				t.Fatalf("%s image count: want=%d got=%d", c.Name, len(c.ExpectedImageURLs), len(imgs))
			}
			for i := range c.ExpectedImageURLs {
				assertStrPtrEq(t, c.Name+" img", c.ExpectedImageURLs[i], imgs[i])
			}
		}
		if c.ExpectedPlainContains != nil {
			plain := bangumi.PlainText(parsed.Nodes)
			for _, sub := range c.ExpectedPlainContains {
				if !strings.Contains(plain, sub) {
					t.Fatalf("%s plain missing %q in %q", c.Name, sub, plain)
				}
			}
		}
	}
}

func TestParityDanmakuLayout(t *testing.T) {
	var fx struct {
		ScrollCases []struct {
			Name      string `json:"name"`
			LaneCount int    `json:"laneCount"`
			Steps     []struct {
				Action       string  `json:"action"`
				TimeSec      float64 `json:"timeSec"`
				Width        float32 `json:"width"`
				Speed        float32 `json:"speed"`
				Lane         int     `json:"lane"`
				ExpectedLane int     `json:"expectedLane"`
			} `json:"steps"`
		} `json:"scrollCases"`
		FixedCases []struct {
			Name      string `json:"name"`
			LaneCount int    `json:"laneCount"`
			Steps     []struct {
				Action       string  `json:"action"`
				TimeSec      float64 `json:"timeSec"`
				DurationSec  float64 `json:"durationSec"`
				Lane         int     `json:"lane"`
				ExpectedLane int     `json:"expectedLane"`
			} `json:"steps"`
		} `json:"fixedCases"`
	}
	if err := json.Unmarshal(loadFixture(t, "danmaku_layout.json"), &fx); err != nil {
		t.Fatal(err)
	}
	for _, c := range fx.ScrollCases {
		alloc := danmaku.NewScrollLaneAllocator(c.LaneCount)
		for idx, st := range c.Steps {
			switch st.Action {
			case "find":
				if got := alloc.FindAvailableLane(st.TimeSec, st.Speed); got != st.ExpectedLane {
					t.Fatalf("%s step %d find: want=%d got=%d", c.Name, idx, st.ExpectedLane, got)
				}
			case "occupy":
				alloc.Occupy(st.Lane, st.TimeSec, st.Width)
			case "allocate":
				if got := alloc.Allocate(st.TimeSec, st.Width, st.Speed); got != st.ExpectedLane {
					t.Fatalf("%s step %d allocate: want=%d got=%d", c.Name, idx, st.ExpectedLane, got)
				}
			}
		}
	}
	for _, c := range fx.FixedCases {
		alloc := danmaku.NewFixedLaneAllocator(c.LaneCount)
		for idx, st := range c.Steps {
			switch st.Action {
			case "find":
				if got := alloc.FindAvailableLane(st.TimeSec); got != st.ExpectedLane {
					t.Fatalf("%s step %d find: want=%d got=%d", c.Name, idx, st.ExpectedLane, got)
				}
			case "occupy":
				alloc.Occupy(st.Lane, st.TimeSec, st.DurationSec)
			case "allocate":
				if got := alloc.Allocate(st.TimeSec, st.DurationSec); got != st.ExpectedLane {
					t.Fatalf("%s step %d allocate: want=%d got=%d", c.Name, idx, st.ExpectedLane, got)
				}
			}
		}
	}
}

func TestParityDanmakuPreprocess(t *testing.T) {
	var fx struct {
		Cases []struct {
			Name    string `json:"name"`
			Options struct {
				HideScroll      bool     `json:"hideScroll"`
				HideTop         bool     `json:"hideTop"`
				HideBottom      bool     `json:"hideBottom"`
				HideColored     bool     `json:"hideColored"`
				MergeDuplicates bool     `json:"mergeDuplicates"`
				BlockedKeywords []string `json:"blockedKeywords"`
			} `json:"options"`
			Entries []struct {
				TimeSec float64 `json:"timeSec"`
				Mode    int     `json:"mode"`
				Color   int     `json:"color"`
				Text    string  `json:"text"`
			} `json:"entries"`
			Expected []struct {
				TimeSec float64 `json:"timeSec"`
				Mode    int     `json:"mode"`
				Color   int     `json:"color"`
				Text    string  `json:"text"`
			} `json:"expected"`
		} `json:"cases"`
	}
	if err := json.Unmarshal(loadFixture(t, "danmaku_preprocess.json"), &fx); err != nil {
		t.Fatal(err)
	}
	for _, c := range fx.Cases {
		entries := make([]dandan.CommentEntry, len(c.Entries))
		for i, e := range c.Entries {
			entries[i] = dandan.CommentEntry{
				TimeSec: e.TimeSec,
				Mode:    dandan.Mode(e.Mode),
				Color:   e.Color,
				Text:    e.Text,
			}
		}
		got := danmaku.PreprocessEntries(entries, danmaku.PreprocessOptions{
			HideScroll:      c.Options.HideScroll,
			HideTop:         c.Options.HideTop,
			HideBottom:      c.Options.HideBottom,
			HideColored:     c.Options.HideColored,
			MergeDuplicates: c.Options.MergeDuplicates,
			BlockedKeywords: c.Options.BlockedKeywords,
		})
		if len(got) != len(c.Expected) {
			t.Fatalf("%s size: want=%d got=%d (%+v)", c.Name, len(c.Expected), len(got), got)
		}
		for i, want := range c.Expected {
			g := got[i]
			if g.TimeSec != want.TimeSec || int(g.Mode) != want.Mode || g.Color != want.Color || g.Text != want.Text {
				t.Fatalf("%s[%d]: want=%+v got=%+v", c.Name, i, want, g)
			}
		}
	}
}
