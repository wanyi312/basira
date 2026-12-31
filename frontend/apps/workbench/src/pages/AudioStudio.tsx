import { usePerm } from '@basira/auth';
import { Button, Drawer, Empty } from 'antd';
import { CloudUploadOutlined } from '@ant-design/icons';
import { useCallback, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate, useParams, useSearchParams } from 'react-router';
import { AssetList } from '../analysis/AssetList';
import { Uploader } from '../analysis/Uploader';
import { Workbench } from '../analysis/Workbench';

/**
 * 音频分析台（与演示系统一致）：左栏音频列表和上传；中栏播放、波形、说话人时间轨、转写与译文；
 * 右栏摘要、实体、关系、证据池、说话人与声纹、处理记录。实时音频信源尚未接入。
 */
export default function AudioStudio() {
  const { id } = useParams();
  const { t } = useTranslation('wb');
  const nav = useNavigate();
  const [sp] = useSearchParams();
  const keep = sp.toString() ? `?${sp.toString()}` : '';
  const [uploading, setUploading] = useState(false);
  const canUpload = usePerm('source.asset:upload');
  // 从菜单进入（未指定素材）时默认打开列表第一条；用 replace，返回键不会回到空白页。
  const openDefault = useCallback((x: string) => nav(`/audio/${x}${keep}`, { replace: true }), [nav, keep]);
  return (
    <div className="basira-wb">
      <AssetList
        kind="audio"
        selected={id}
        onSelect={(x) => nav(`/audio/${x}${keep}`)}
        onDefault={openDefault}
        header={
          canUpload && (
            <Button block type="primary" icon={<CloudUploadOutlined />} style={{ marginBlockEnd: 8 }} onClick={() => setUploading(true)}>
              {t('analysis.audio.upload')}
            </Button>
          )
        }
      />
      {id ? (
        <Workbench key={id} kind="audio" assetId={id} />
      ) : (
        <div className="basira-wb-empty">
          <Empty description={t('analysis.audio.pick')} />
        </div>
      )}
      <Drawer open={uploading} onClose={() => setUploading(false)} title={t('analysis.audio.upload')} width={560} destroyOnClose>
        <Uploader kind="audio" onUploaded={(assetId) => nav(`/audio/${assetId}`)} />
      </Drawer>
    </div>
  );
}
