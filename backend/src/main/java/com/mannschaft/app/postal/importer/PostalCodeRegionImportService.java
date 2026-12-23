package com.mannschaft.app.postal.importer;

import com.mannschaft.app.postal.repository.PostalCodeRegionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.Reader;

/**
 * 日本郵便 KEN_ALL（utf_ken_all.csv）を {@code postal_code_regions} へ取り込む（CMP-261216-1824）。
 *
 * <p>先頭列＝5桁の全国地方公共団体コード、3列目＝7桁郵便番号。同じ (郵便番号, 市区町村) の重複行
 * （町域名の長い行の分割など）は1行にまとめて upsert し、取り込み後に今回の CSV に無い行を削除する。
 * 起動は月次ジョブ＋gradle タスク（GeonamesImport と同じ流儀。登録は出陣で行う）。</p>
 *
 * <p><b>試練骨格</b>: 本体は出陣で実装する。現状は何も取り込まない。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PostalCodeRegionImportService {

    private final PostalCodeRegionRepository postalCodeRegionRepository;

    /**
     * KEN_ALL の CSV（UTF-8）を取り込む。
     *
     * @param csv utf_ken_all.csv の内容
     * @return 取り込み結果
     */
    public ImportResult importKenAll(Reader csv) {
        // 試練骨格: 出陣で実装する。
        return new ImportResult(0, 0);
    }

    /**
     * 取り込み結果。
     *
     * @param upsertedRows 今回の CSV から upsert した (郵便番号, 市区町村) の行数
     * @param deletedRows  今回の CSV に無かったため削除した行数
     */
    public record ImportResult(int upsertedRows, int deletedRows) {
    }
}
