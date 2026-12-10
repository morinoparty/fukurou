package party.morino.fukurou.server.velocity

import party.morino.fukurou.server.ServerType

/** 後ろにサーバーを持てる種類（プロキシ）。ServerSpec.backend で後ろのサーバーを宣言する。 */
public interface ProxyType : ServerType {
    /** 後ろのサーバーの種類。すべてのバックエンドに共通。 */
    public val backend: ServerType
}
