package glassredis.command.impl;

import glassredis.command.Command;
import glassredis.command.Context;
import glassredis.command.Errors;
import glassredis.command.IndexRange;
import glassredis.command.LexRanges;
import glassredis.command.Lookup;
import glassredis.command.Numbers;
import glassredis.command.Options;
import glassredis.command.ScoreRanges;
import glassredis.resp.RespValue;
import glassredis.store.Key;
import glassredis.store.LexRange;
import glassredis.store.ScoreRange;
import glassredis.store.SortedSetValue;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

/**
 * ZRANGE key start stop [BYSCORE|BYLEX] [REV] [LIMIT offset count] [WITHSCORES]
 * ZREVRANGE, ZRANGEBYSCORE, ZREVRANGEBYSCORE - REV/BYSCORE를 이름으로 고정한 같은 구현 (zrangeGenericCommand)
 * REV 점수·사전순 구간은 max min 순서
 * BYSCORE/BYLEX/REV 는 한 번만 - 두 번째나 이름으로 정해진 방식의 재지정은 syntax error
 * 순위 방식 LIMIT 거부 - count 가 -1 이 아닐 때만 (opt_limit != -1), offset 은 무관
 */
public final class ZrangeCommand implements Command {

    /** zrange_type - ZRANGE_RANK, ZRANGE_SCORE, ZRANGE_LEX */
    private enum RangeType { RANK, SCORE, LEX }

    private final String name;
    /** BYSCORE/BYLEX/REV 옵션은 ZRANGE 전용 - 나머지는 이름으로 방식 고정 */
    private final boolean acceptsModeOptions;
    /** 이름으로 정해진 방식 - 점수는 ZRANGEBYSCORE 계열, ZRANGE 는 옵션 없으면 순위 */
    private final RangeType fixedType;
    /** 이름으로 정해진 역순 - ZREV* 계열 */
    private final boolean descending;

    private ZrangeCommand(String name, boolean acceptsModeOptions, RangeType fixedType, boolean descending) {
        this.name = name;
        this.acceptsModeOptions = acceptsModeOptions;
        this.fixedType = fixedType;
        this.descending = descending;
    }

    public static ZrangeCommand zrange() {
        return new ZrangeCommand("ZRANGE", true, RangeType.RANK, false);
    }

    public static ZrangeCommand zrevrange() {
        return new ZrangeCommand("ZREVRANGE", false, RangeType.RANK, true);
    }

    public static ZrangeCommand zrangeByScore() {
        return new ZrangeCommand("ZRANGEBYSCORE", false, RangeType.SCORE, false);
    }

    public static ZrangeCommand zrevrangeByScore() {
        return new ZrangeCommand("ZREVRANGEBYSCORE", false, RangeType.SCORE, true);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public int arity() {
        return -4;
    }

    @Override
    public RespValue execute(Context ctx, List<byte[]> args) {
        RangeType type = fixedType;
        boolean reverse = descending;
        boolean withScores = false;
        long offset = 0;
        long count = -1;
        for (int i = 3; i < args.size(); i++) {
            byte[] option = args.get(i);
            if (Options.is(option, "WITHSCORES")) {
                withScores = true;
            } else if (Options.is(option, "LIMIT") && i + 2 < args.size()) {
                OptionalLong parsedOffset = Numbers.parseLong(args.get(i + 1));
                if (parsedOffset.isEmpty()) {
                    return Errors.notAnInteger();
                }
                OptionalLong parsedCount = Numbers.parseLong(args.get(i + 2));
                if (parsedCount.isEmpty()) {
                    return Errors.notAnInteger();
                }
                offset = parsedOffset.getAsLong();
                count = parsedCount.getAsLong();
                i += 2;
            } else if (acceptsModeOptions && !reverse && Options.is(option, "REV")) {
                reverse = true;
            } else if (acceptsModeOptions && type == RangeType.RANK && Options.is(option, "BYLEX")) {
                type = RangeType.LEX;
            } else if (acceptsModeOptions && type == RangeType.RANK && Options.is(option, "BYSCORE")) {
                type = RangeType.SCORE;
            } else {
                return Errors.syntaxError();
            }
        }
        if (count != -1 && type == RangeType.RANK) {
            return Errors.limitNeedsByScore();
        }
        if (withScores && type == RangeType.LEX) {
            return Errors.withScoresNotWithByLex();
        }

        byte[] min = args.get(reverse ? 2 : 1);
        byte[] max = args.get(reverse ? 1 : 2);
        ScoreRange scores = null;
        LexRange lexes = null;
        OptionalLong start = OptionalLong.empty();
        OptionalLong stop = OptionalLong.empty();
        if (type == RangeType.SCORE) {
            scores = ScoreRanges.parse(min, max);
            if (scores == null) {
                return Errors.minOrMaxNotAFloat();
            }
        } else if (type == RangeType.LEX) {
            lexes = LexRanges.parse(min, max);
            if (lexes == null) {
                return Errors.minOrMaxNotAStringRange();
            }
        } else {
            start = Numbers.parseLong(args.get(1));
            stop = Numbers.parseLong(args.get(2));
            if (start.isEmpty() || stop.isEmpty()) {
                return Errors.notAnInteger();
            }
        }

        Lookup<SortedSetValue> found = Lookup.zset(ctx, new Key(args.get(0)), RespValue.EMPTY_ARRAY);
        if (found.reply() != null) {
            return found.reply();
        }
        SortedSetValue zset = found.value();

        List<RespValue> items = new ArrayList<>();
        if (type == RangeType.LEX) {
            zset.forEachInLexRange(lexes, offset, count, reverse,
                    member -> items.add(new RespValue.BulkString(member)));
            return new RespValue.Array(items);
        }

        // 순위·점수는 모두 순위 구간으로 변환 후 조회
        long from;
        long to;
        if (type == RangeType.SCORE) {
            long size = zset.size();
            // 음수 offset 은 끝까지 건너뛰어 빈 결과, 크기 이상이면 즉시 빈 결과 (genericZrangebyscoreCommand)
            if (offset < 0 || offset >= size) {
                return RespValue.EMPTY_ARRAY;
            }
            long first = zset.firstRankIn(scores);
            long last = zset.lastRankIn(scores);
            if (first == -1 || last == -1 || first > last) {
                return RespValue.EMPTY_ARRAY;
            }
            // REV면 높은 점수 기준 순위로 변환
            from = reverse ? size - 1 - last : first;
            to = reverse ? size - 1 - first : last;
            // offset < size 라 덧셈 넘침 없음, count 는 남은 개수와 비교만 - 음수 count 는 무제한
            from += offset;
            if (count >= 0 && count < to - from + 1) {
                to = from + count - 1;
            }
            if (from > to) {
                return RespValue.EMPTY_ARRAY;
            }
        } else {
            IndexRange ranks = IndexRange.of(start.getAsLong(), stop.getAsLong(), zset.size());
            if (ranks == null) {
                return RespValue.EMPTY_ARRAY;
            }
            from = ranks.start();
            to = ranks.end();
        }

        boolean includeScores = withScores;
        zset.forEachInRankRange(from, to, reverse, (member, score) -> {
            items.add(new RespValue.BulkString(member));
            if (includeScores) {
                items.add(new RespValue.BulkString(Numbers.formatDouble(score)));
            }
        });
        return new RespValue.Array(items);
    }
}
